import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;

/**
 * Offline zero-GPU PNG ROI cropper with nearest-neighbor zoom, 1px pixel grid, and screen-space
 * coordinate ruler (extracted from {@link VoxelCDebugCli} to keep AWT/ImageIO isolated).
 */
final class OfflineImageCropper {

    private static final int MAX_CROP_OUTPUT_EDGE = 4_096;

    private OfflineImageCropper() {}

    static int handleOfflineCrop(List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        List<String> pos = VoxelCDebugCli.positionalArgs(args);
        String roiSpec = VoxelCDebugCli.parseStrOpt(args, "--roi", "");
        if (pos.isEmpty() || roiSpec.isEmpty()) {
            err.println(
                    "Usage: crop <inputPng> --roi x,y,w,h [--zoom 8] [--out path.png] [--no-grid] [--no-ruler]");
            return 2;
        }
        Path inPath = Path.of(pos.getFirst()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(inPath)) {
            err.println("Input PNG not found: " + inPath);
            return 2;
        }
        String[] parts = roiSpec.trim().split("[,xX\\s]+");
        if (parts.length != 4) {
            err.println("Invalid --roi (expected x,y,w,h): " + roiSpec);
            return 2;
        }
        BufferedImage src = ImageIO.read(inPath.toFile());
        if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
            err.println("Failed to decode input image (unsupported or corrupt PNG): " + inPath);
            return 2;
        }
        int rx = Math.clamp(Integer.parseInt(parts[0]), 0, Math.max(0, src.getWidth() - 1));
        int ry = Math.clamp(Integer.parseInt(parts[1]), 0, Math.max(0, src.getHeight() - 1));
        int rw = Math.clamp(Integer.parseInt(parts[2]), 1, Math.max(1, src.getWidth() - rx));
        int rh = Math.clamp(Integer.parseInt(parts[3]), 1, Math.max(1, src.getHeight() - ry));
        int zoomOpt = VoxelCDebugCli.parseIntOpt(args, "--zoom", 0);
        int zoom =
                zoomOpt > 0
                        ? Math.clamp(zoomOpt, 1, 16)
                        : Math.clamp(384 / Math.max(1, Math.max(rw, rh)), 1, 8);
        boolean grid = !args.contains("--no-grid");
        boolean ruler = !args.contains("--no-ruler");
        int ox = ruler ? 38 : 0;
        int oy = ruler ? 20 : 0;
        long outW = (long) rw * zoom + ox;
        long outH = (long) rh * zoom + oy;
        if (outW > MAX_CROP_OUTPUT_EDGE || outH > MAX_CROP_OUTPUT_EDGE) {
            err.println(
                    "Crop output "
                            + outW
                            + "x"
                            + outH
                            + " exceeds maximum "
                            + MAX_CROP_OUTPUT_EDGE
                            + "x"
                            + MAX_CROP_OUTPUT_EDGE
                            + "; reduce --roi size or --zoom factor.");
            return 2;
        }
        int zw = rw * zoom;
        int zh = rh * zoom;

        BufferedImage dst = new BufferedImage(zw + ox, zh + oy, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(new Color(0xFF12161E, true));
            g.fillRect(0, 0, dst.getWidth(), dst.getHeight());
            for (int py = 0; py < rh; py++) {
                for (int px = 0; px < rw; px++) {
                    g.setColor(new Color(src.getRGB(rx + px, ry + py), true));
                    g.fillRect(ox + px * zoom, oy + py * zoom, zoom, zoom);
                }
            }
            if (grid && zoom >= 4) {
                g.setColor(new Color(255, 255, 255, 32));
                for (int px = 0; px <= rw; px++) {
                    g.drawLine(ox + px * zoom, oy, ox + px * zoom, oy + zh);
                }
                for (int py = 0; py <= rh; py++) {
                    g.drawLine(ox, oy + py * zoom, ox + zw, oy + py * zoom);
                }
            }
            if (ruler) {
                g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
                g.setColor(new Color(140, 160, 190));
                g.drawString("x/y", 4, oy - 6);
                int step = Math.max(4, Math.max(rw, rh) / 6);
                for (int sx = rx; sx < rx + rw; sx += step) {
                    int dx = ox + (sx - rx) * zoom;
                    g.setColor(new Color(190, 210, 240));
                    g.drawLine(dx, oy - 5, dx, oy);
                    g.drawString(Integer.toString(sx), Math.min(ox + zw - 24, dx + 2), oy - 6);
                }
                for (int sy = ry; sy < ry + rh; sy += step) {
                    int dy = oy + (sy - ry) * zoom;
                    g.setColor(new Color(190, 210, 240));
                    g.drawLine(ox - 5, dy, ox, dy);
                    g.drawString(Integer.toString(sy), 3, Math.min(oy + zh - 2, dy + 9));
                }
            }
        } finally {
            g.dispose();
        }
        String outOpt = VoxelCDebugCli.parseStrOpt(args, "--out", "");
        Path outPath =
                !outOpt.isEmpty()
                        ? Path.of(outOpt).toAbsolutePath().normalize()
                        : inPath.resolveSibling(
                                inPath.getFileName().toString().replaceFirst("\\.png$", "")
                                        + "_crop_"
                                        + rx
                                        + "_"
                                        + ry
                                        + "_"
                                        + rw
                                        + "x"
                                        + rh
                                        + ".png");
        if (outPath.getParent() != null) {
            Files.createDirectories(outPath.getParent());
        }
        ImageIO.write(dst, "png", outPath.toFile());
        out.println(
                "{\"ok\":true,\"outputPath\":"
                        + VoxelCDebugCli.quote(outPath.toString())
                        + ",\"roi\":{\"x\":"
                        + rx
                        + ",\"y\":"
                        + ry
                        + ",\"width\":"
                        + rw
                        + ",\"height\":"
                        + rh
                        + "},\"zoom\":"
                        + zoom
                        + ",\"width\":"
                        + dst.getWidth()
                        + ",\"height\":"
                        + dst.getHeight()
                        + "}");
        return 0;
    }
}
