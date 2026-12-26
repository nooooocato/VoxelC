package dev.voxelc.debug.core.capture;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Composite;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Composes LLM-friendly diagnostic images: arbitrary ROI nearest-neighbor zoomed slices with pixel
 * grids, coordinate rulers ({@code top-left (0, 0)}) for unambiguous {@code (x, y)} localization,
 * aspect-preserving downscaling, premultiplied World+Hand compositing, and multi-view contact
 * grids.
 */
public final class ImageRoiAndGridComposer {

    static final int SHEET_BG_ARGB = 0xFF1E222A;
    static final int RULER_BG_ARGB = 0xFF12161E;
    private static final int RULER_TOP_PX = 20;
    private static final int RULER_LEFT_PX = 38;

    /** Screen-space Region of Interest in top-left {@code (0, 0)} pixel coordinates. */
    public record RoiRect(int x, int y, int width, int height) {
        public RoiRect {
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException(
                        "ROI width and height must be > 0: " + width + "x" + height);
            }
        }

        /** Parses {@code "x,y,w,h"} into a {@link RoiRect}. */
        public static RoiRect parse(String spec) {
            if (spec == null || spec.isBlank()) {
                throw new IllegalArgumentException("ROI spec must be 'x,y,w,h'");
            }
            String[] parts = spec.trim().split("[,xX\\s]+");
            if (parts.length != 4) {
                throw new IllegalArgumentException(
                        "ROI spec must have 4 integers 'x,y,w,h': " + spec);
            }
            return new RoiRect(
                    Integer.parseInt(parts[0].trim()),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim()),
                    Integer.parseInt(parts[3].trim()));
        }

        /** Clamps this ROI to {@code [0, imgW) x [0, imgH)}. */
        public RoiRect clampTo(int imgW, int imgH) {
            int cx = Math.clamp(x, 0, Math.max(0, imgW - 1));
            int cy = Math.clamp(y, 0, Math.max(0, imgH - 1));
            int cw = Math.clamp(width, 1, Math.max(1, imgW - cx));
            int ch = Math.clamp(height, 1, Math.max(1, imgH - cy));
            return new RoiRect(cx, cy, cw, ch);
        }
    }

    private ImageRoiAndGridComposer() {}

    /**
     * Alpha-composites a premultiplied-alpha overlay image (such as {@link
     * CaptureStage#AFTER_HAND}) over {@code base} (such as {@link CaptureStage#AFTER_TRANSLUCENT}),
     * matching Renderpearl's {@code TRANSLUCENT_PREMULTIPLIED_ALPHA} resolve blend ({@code src +
     * dst * (1 - srcA)}).
     */
    public static BufferedImage compositePremultipliedOver(
            BufferedImage base, BufferedImage overlay) {
        if (base == null) {
            return overlay;
        }
        if (overlay == null) {
            return base;
        }
        int w = base.getWidth();
        int h = base.getHeight();
        int ow = overlay.getWidth();
        int oh = overlay.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int dst = base.getRGB(x, y);
                if (x >= ow || y >= oh) {
                    out.setRGB(x, y, dst);
                    continue;
                }
                int src = overlay.getRGB(x, y);
                int srcA = (src >>> 24) & 0xFF;
                if (srcA == 0) {
                    out.setRGB(x, y, dst);
                } else if (srcA == 255) {
                    out.setRGB(x, y, 0xFF000000 | (src & 0x00FFFFFF));
                } else {
                    float invA = 1.0f - (srcA / 255.0f);
                    int dstA = (dst >>> 24) & 0xFF;
                    int r =
                            Math.clamp(
                                    ((src >>> 16) & 0xFF)
                                            + Math.round(((dst >>> 16) & 0xFF) * invA),
                                    0,
                                    255);
                    int g =
                            Math.clamp(
                                    ((src >>> 8) & 0xFF) + Math.round(((dst >>> 8) & 0xFF) * invA),
                                    0,
                                    255);
                    int b = Math.clamp((src & 0xFF) + Math.round((dst & 0xFF) * invA), 0, 255);
                    int a = Math.clamp(srcA + Math.round(dstA * invA), 0, 255);
                    out.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
                }
            }
        }
        return out;
    }

    /**
     * Crops {@code roi} from {@code src} using nearest-neighbor integer magnification, optionally
     * overlaying a 1-pixel grid (when {@code zoom >= 4}) and true screen-space coordinate rulers.
     */
    public static BufferedImage cropAndZoom(
            BufferedImage src,
            RoiRect roi,
            int zoomFactor,
            boolean drawPixelGrid,
            boolean drawRuler) {
        if (src == null) {
            return new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        }
        RoiRect c = roi.clampTo(src.getWidth(), src.getHeight());
        int zoom =
                zoomFactor > 0
                        ? Math.clamp(zoomFactor, 1, 16)
                        : Math.clamp(384 / Math.max(1, Math.max(c.width(), c.height())), 1, 8);
        int zoomedW = c.width() * zoom;
        int zoomedH = c.height() * zoom;
        int ox = drawRuler ? RULER_LEFT_PX : 0;
        int oy = drawRuler ? RULER_TOP_PX : 0;

        BufferedImage out =
                new BufferedImage(zoomedW + ox, zoomedH + oy, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(new Color(RULER_BG_ARGB, true));
            g.fillRect(0, 0, out.getWidth(), out.getHeight());
            Composite prevComposite = g.getComposite();
            g.setComposite(AlphaComposite.Src);
            for (int py = 0; py < c.height(); py++) {
                for (int px = 0; px < c.width(); px++) {
                    g.setColor(new Color(src.getRGB(c.x() + px, c.y() + py), true));
                    g.fillRect(ox + px * zoom, oy + py * zoom, zoom, zoom);
                }
            }
            g.setComposite(prevComposite);
            if (drawPixelGrid && zoom >= 4) {
                g.setColor(new Color(255, 255, 255, 32));
                for (int px = 0; px <= c.width(); px++) {
                    g.drawLine(ox + px * zoom, oy, ox + px * zoom, oy + zoomedH);
                }
                for (int py = 0; py <= c.height(); py++) {
                    g.drawLine(ox, oy + py * zoom, ox + zoomedW, oy + py * zoom);
                }
            }
            if (drawRuler) {
                int step = chooseTickStep(Math.max(c.width(), c.height()), zoomedW);
                drawRulerStrips(
                        g, ox, oy, zoomedW, zoomedH, c.x(), c.y(), c.width(), c.height(), step);
            }
        } finally {
            g.dispose();
        }
        return out;
    }

    /**
     * Adds top/left screen-space pixel coordinate rulers and faint reference grid lines to {@code
     * src}.
     */
    public static BufferedImage addCoordinateRuler(BufferedImage src, int tickStepPx) {
        if (src == null) {
            return new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        }
        int w = src.getWidth();
        int h = src.getHeight();
        int step = tickStepPx > 0 ? tickStepPx : (Math.max(w, h) >= 600 ? 100 : 50);
        BufferedImage out =
                new BufferedImage(w + RULER_LEFT_PX, h + RULER_TOP_PX, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(new Color(RULER_BG_ARGB, true));
            g.fillRect(0, 0, out.getWidth(), out.getHeight());
            g.drawImage(src, RULER_LEFT_PX, RULER_TOP_PX, null);
            drawRulerStrips(g, RULER_LEFT_PX, RULER_TOP_PX, w, h, 0, 0, w, h, step);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** Downscales {@code src} preserving aspect ratio if {@code max(width, height) > maxEdge}. */
    public static BufferedImage downscaleMaxEdge(BufferedImage src, int maxEdge) {
        if (src == null || maxEdge <= 0) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        int longest = Math.max(w, h);
        if (longest <= maxEdge) {
            return src;
        }
        double scale = (double) maxEdge / longest;
        int dw = Math.max(1, (int) Math.round(w * scale));
        int dh = Math.max(1, (int) Math.round(h * scale));
        BufferedImage out = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(src, 0, 0, dw, dh, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** Composes labeled multi-view debug captures into an LLM-friendly contact-sheet grid PNG. */
    public static BufferedImage composeViewGrid(
            Map<String, BufferedImage> labeledViews, boolean withRuler) {
        if (labeledViews == null || labeledViews.isEmpty()) {
            return new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        }
        List<Map.Entry<String, BufferedImage>> entries = new ArrayList<>(labeledViews.entrySet());
        int count = entries.size();
        int cols = count <= 2 ? count : (count <= 4 ? 2 : 3);
        int rows = (count + cols - 1) / cols;
        int maxCellW = cols >= 3 ? 420 : 620;
        BufferedImage first = entries.getFirst().getValue();
        int cellW = Math.min(maxCellW, Math.max(1, first.getWidth()));
        int cellH =
                Math.max(
                        1,
                        Math.round(
                                first.getHeight()
                                        * (cellW / (float) Math.max(1, first.getWidth()))));
        int rulerLeft = withRuler ? RULER_LEFT_PX : 0;
        int rulerTop = withRuler ? RULER_TOP_PX : 0;
        int panelW = cellW + rulerLeft;
        int panelH = cellH + rulerTop;
        int pad = 6;
        int labelH = 20;
        int totalW = cols * panelW + (cols + 1) * pad;
        int totalH = rows * (panelH + labelH) + (rows + 1) * pad;

        BufferedImage grid = new BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = grid.createGraphics();
        try {
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(new Color(SHEET_BG_ARGB, true));
            g.fillRect(0, 0, totalW, totalH);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 12));
            for (int i = 0; i < count; i++) {
                int col = i % cols;
                int row = i / cols;
                int x = pad + col * (panelW + pad);
                int y = pad + row * (panelH + labelH + pad);
                Map.Entry<String, BufferedImage> e = entries.get(i);
                g.setColor(new Color(0xFF10141C, true));
                g.fillRect(x, y, panelW, labelH);
                g.setColor(Color.WHITE);
                g.drawString(e.getKey(), x + 6, y + 14);
                BufferedImage src = e.getValue();
                if (withRuler) {
                    g.setColor(new Color(RULER_BG_ARGB, true));
                    g.fillRect(x, y + labelH, panelW, panelH);
                    g.drawImage(src, x + rulerLeft, y + labelH + rulerTop, cellW, cellH, null);
                    int step = chooseTickStep(Math.max(src.getWidth(), src.getHeight()), cellW);
                    drawRulerStrips(
                            g,
                            x + rulerLeft,
                            y + labelH + rulerTop,
                            cellW,
                            cellH,
                            0,
                            0,
                            src.getWidth(),
                            src.getHeight(),
                            step);
                } else {
                    g.drawImage(src, x, y + labelH, cellW, cellH, null);
                }
            }
        } finally {
            g.dispose();
        }
        return grid;
    }

    /**
     * Composes two equal-size labeled patches side-by-side (e.g. {@code Shaded | VisPrim} for
     * X-ray).
     */
    public static BufferedImage composeSideBySidePair(
            String leftLabel, BufferedImage left, String rightLabel, BufferedImage right) {
        int lw = left != null ? left.getWidth() : 1;
        int lh = left != null ? left.getHeight() : 1;
        int rw = right != null ? right.getWidth() : lw;
        int rh = right != null ? right.getHeight() : lh;
        int pad = 6;
        int labelH = 20;
        int totalW = lw + rw + pad * 3;
        int totalH = Math.max(lh, rh) + labelH + pad * 2;
        BufferedImage out = new BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(new Color(SHEET_BG_ARGB, true));
            g.fillRect(0, 0, totalW, totalH);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
            g.setColor(new Color(0xFF10141C, true));
            g.fillRect(pad, pad, lw, labelH);
            g.fillRect(pad * 2 + lw, pad, rw, labelH);
            g.setColor(Color.WHITE);
            g.drawString(leftLabel, pad + 5, pad + 14);
            g.drawString(rightLabel, pad * 2 + lw + 5, pad + 14);
            if (left != null) {
                g.drawImage(left, pad, pad + labelH, null);
            }
            if (right != null) {
                g.drawImage(right, pad * 2 + lw, pad + labelH, null);
            }
        } finally {
            g.dispose();
        }
        return out;
    }

    static void drawRulerStrips(
            Graphics2D g,
            int ox,
            int oy,
            int drawW,
            int drawH,
            int srcOriginX,
            int srcOriginY,
            int srcW,
            int srcH,
            int stepSrcPx) {
        g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
        g.setColor(new Color(140, 160, 190));
        g.drawString("x/y", 4, oy - 6);
        int firstX = ((srcOriginX + stepSrcPx - 1) / stepSrcPx) * stepSrcPx;
        for (int sx = firstX; sx < srcOriginX + srcW; sx += stepSrcPx) {
            int dx = ox + (int) Math.round((sx - srcOriginX) * (double) drawW / Math.max(1, srcW));
            g.setColor(new Color(190, 210, 240));
            g.drawLine(dx, oy - 5, dx, oy);
            g.drawString(Integer.toString(sx), Math.min(ox + drawW - 24, dx + 2), oy - 6);
            g.setColor(new Color(255, 255, 255, 26));
            g.drawLine(dx, oy, dx, oy + drawH);
        }
        int firstY = ((srcOriginY + stepSrcPx - 1) / stepSrcPx) * stepSrcPx;
        for (int sy = firstY; sy < srcOriginY + srcH; sy += stepSrcPx) {
            int dy = oy + (int) Math.round((sy - srcOriginY) * (double) drawH / Math.max(1, srcH));
            g.setColor(new Color(190, 210, 240));
            g.drawLine(ox - 5, dy, ox, dy);
            g.drawString(Integer.toString(sy), 3, Math.min(oy + drawH - 2, dy + 9));
            g.setColor(new Color(255, 255, 255, 26));
            g.drawLine(ox, dy, ox + drawW, dy);
        }
    }

    private static int chooseTickStep(int srcSpan, int drawSpan) {
        int[] candidates = {4, 8, 10, 16, 25, 50, 100, 200};
        for (int step : candidates) {
            double pxPerTick = (double) drawSpan * step / Math.max(1, srcSpan);
            if (pxPerTick >= 44.0) {
                return step;
            }
        }
        return 200;
    }
}
