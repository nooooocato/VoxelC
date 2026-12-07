package dev.voxelc.debug.core.capture;

import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.imageio.ImageIO;

/**
 * Decodes raw GPU staging snapshots ({@link CaptureSnapshot}) into PNG visualizations and
 * structured JSON reports using JDK {@link ImageIO} with zero external dependencies.
 */
public final class PassArtifactDecoder {

    /** Bright magenta sentinel highlighting {@code depth == 0.0} or non-finite ({@code NaN}/Inf) pixels. */
    public static final int MAGENTA_ARGB = 0xFFFF00FF;
    private static final int SKY_VIS_ARGB = 0xFF10141C;
    private static final int SHEET_BG_ARGB = 0xFF1E222A;
    private static final int STREAM0_VOXEL_ARGB = 0xFF38B261;
    private static final int STREAM1_GENERAL_ARGB = 0xFFE59A28;
    private static final int STREAM2_DYNAMIC_ARGB = 0xFF2EC4E6;
    private static final int TILE_FLAG_HAS_GENERAL = 0x80000000;
    private static final int TILE_FLAG_HAS_MICRO = 0x40000000;
    private static final int TILE_FLAG_HAS_CUTOUT = 0x20000000;
    private static final int TILE_COUNT_MASK = 0x1FFFFFFF;

    /** Summary manifest of artifacts written for one {@link CaptureSnapshot}. */
    public record ArtifactManifest(
            Path outputDir,
            List<Path> writtenFiles,
            String countersJson
    ) {
    }

    private PassArtifactDecoder() {
    }

    /** Writes all PNG, binary, and JSON artifacts for {@code snapshot} into {@code outputDir}. */
    public static ArtifactManifest writeArtifacts(CaptureSnapshot snapshot, Path outputDir) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(outputDir, "outputDir");
        Files.createDirectories(outputDir);
        List<Path> written = new ArrayList<>();

        for (CaptureStage stage : CaptureStage.values()) {
            byte[] colorBytes = snapshot.stageColor(stage);
            if (colorBytes != null && colorBytes.length > 0) {
                BufferedImage img = decodeColorImage(
                        colorBytes, snapshot.width(), snapshot.height(), snapshot.colorPrecision());
                Path p = outputDir.resolve(stage.fileStem() + ".png");
                ImageIO.write(img, "png", p.toFile());
                written.add(p);
            }
            byte[] depthBytes = snapshot.stageDepth(stage);
            if (depthBytes != null && depthBytes.length > 0) {
                BufferedImage img = decodeFloatDepthImage(depthBytes, snapshot.width(), snapshot.height());
                Path p = outputDir.resolve(stage.fileStem() + "_depth.png");
                ImageIO.write(img, "png", p.toFile());
                written.add(p);
            }
        }

        if (snapshot.visBufferBytes() != null && snapshot.visBufferBytes().length > 0) {
            BufferedImage visPrim = decodeVisPrimImage(snapshot.visBufferBytes(), snapshot.width(), snapshot.height());
            Path primPath = outputDir.resolve("vis_prim.png");
            ImageIO.write(visPrim, "png", primPath.toFile());
            written.add(primPath);

            BufferedImage visDepth = decodeVisDepthImage(snapshot.visBufferBytes(), snapshot.width(), snapshot.height());
            Path depthPath = outputDir.resolve("vis_depth.png");
            ImageIO.write(visDepth, "png", depthPath.toFile());
            written.add(depthPath);

            BufferedImage visStream = decodeVisStreamImage(snapshot.visBufferBytes(), snapshot.width(), snapshot.height());
            Path streamPath = outputDir.resolve("vis_stream.png");
            ImageIO.write(visStream, "png", streamPath.toFile());
            written.add(streamPath);
        }

        if (snapshot.hiZMipBytes() != null && snapshot.hiZMipBytes().length > 0) {
            BufferedImage hiZSheet = decodeHiZMipContactSheet(
                    snapshot.hiZMipBytes(), snapshot.width(), snapshot.height(), snapshot.hiZMipCount());
            Path hiZPath = outputDir.resolve("hiz_mips.png");
            ImageIO.write(hiZSheet, "png", hiZPath.toFile());
            written.add(hiZPath);
        }

        if (snapshot.rawSliceBytes() != null) {
            Path binPath = outputDir.resolve("raw_slice.bin");
            Files.write(binPath, snapshot.rawSliceBytes());
            written.add(binPath);

            Path rawJsonPath = outputDir.resolve("raw_slice.json");
            Files.writeString(rawJsonPath, formatRawSliceJson(snapshot), StandardCharsets.UTF_8);
            written.add(rawJsonPath);
        }

        String countersJson = formatCountersJson(snapshot);
        Path countersPath = outputDir.resolve("counters.json");
        Files.writeString(countersPath, countersJson, StandardCharsets.UTF_8);
        written.add(countersPath);

        return new ArtifactManifest(outputDir, List.copyOf(written), countersJson);
    }

    /**
     * Decodes {@code RGBA8_UNORM} or {@code RGBA16F} raw staging bytes into a top-left oriented
     * ARGB {@link BufferedImage} (flipping VoxelC's OpenGL/Renderpearl bottom-up GPU rows).
     */
    public static BufferedImage decodeColorImage(
            byte[] raw, int width, int height, ComputeOutputTarget.ColorPrecision precision) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        if (precision == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F) {
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            int maxPixels = raw.length / 8;
            for (int i = 0; i < width * height && i < maxPixels; i++) {
                int off = i * 8;
                float r = toneMapHalf(bb.getShort(off));
                float g = toneMapHalf(bb.getShort(off + 2));
                float b = toneMapHalf(bb.getShort(off + 4));
                float a = clamp01(Float.float16ToFloat(bb.getShort(off + 6)));
                int argb = (toByte(a) << 24) | (toByte(r) << 16) | (toByte(g) << 8) | toByte(b);
                int gpuY = i / width;
                img.setRGB(i % width, height - 1 - gpuY, argb);
            }
        } else {
            int maxPixels = raw.length / 4;
            for (int i = 0; i < width * height && i < maxPixels; i++) {
                int off = i * 4;
                int r = raw[off] & 0xFF;
                int g = raw[off + 1] & 0xFF;
                int b = raw[off + 2] & 0xFF;
                int a = raw[off + 3] & 0xFF;
                int gpuY = i / width;
                img.setRGB(i % width, height - 1 - gpuY, (a << 24) | (r << 16) | (g << 8) | b);
            }
        }
        return img;
    }

    /** Decodes {@code R32_SFLOAT} depth bytes into top-left orientation; highlights {@code depth <= 0} and NaN/Inf in magenta. */
    public static BufferedImage decodeFloatDepthImage(byte[] raw, int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int maxPixels = raw.length / Float.BYTES;
        for (int i = 0; i < width * height && i < maxPixels; i++) {
            float d = bb.getFloat(i * Float.BYTES);
            int gpuY = i / width;
            img.setRGB(i % width, height - 1 - gpuY, depthToArgb(d));
        }
        return img;
    }

    /** Decodes tile-subblock-swizzled {@link VisBuffer64} primitive IDs into top-left pseudo-color pixels. */
    public static BufferedImage decodeVisPrimImage(byte[] visBytes, int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        ByteBuffer bb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        int maxEntries = visBytes.length / VisBuffer64.BYTE_SIZE;
        boolean swizzled = isTileSwizzledVisBuffer(visBytes.length, width, height);
        for (int gpuY = 0; gpuY < height; gpuY++) {
            int imgY = height - 1 - gpuY;
            for (int x = 0; x < width; x++) {
                int idx = swizzled ? VisBuffer64.tileSubblockIndex(x, gpuY, width) : (gpuY * width + x);
                if (idx < 0 || idx >= maxEntries) {
                    continue;
                }
                long packed = bb.getLong(idx * VisBuffer64.BYTE_SIZE);
                if (VisBuffer64.isSkyVis(packed)) {
                    img.setRGB(x, imgY, SKY_VIS_ARGB);
                    continue;
                }
                int primId = VisBuffer64.unpackPrimId(packed);
                img.setRGB(x, imgY, hashPrimIdToArgb(primId));
            }
        }
        return img;
    }

    /** Decodes tile-subblock-swizzled {@link VisBuffer64} Reversed-Z depths into top-left orientation; highlights {@code 0.0} and NaN/Inf in magenta. */
    public static BufferedImage decodeVisDepthImage(byte[] visBytes, int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        ByteBuffer bb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        int maxEntries = visBytes.length / VisBuffer64.BYTE_SIZE;
        boolean swizzled = isTileSwizzledVisBuffer(visBytes.length, width, height);
        for (int gpuY = 0; gpuY < height; gpuY++) {
            int imgY = height - 1 - gpuY;
            for (int x = 0; x < width; x++) {
                int idx = swizzled ? VisBuffer64.tileSubblockIndex(x, gpuY, width) : (gpuY * width + x);
                if (idx < 0 || idx >= maxEntries) {
                    continue;
                }
                long packed = bb.getLong(idx * VisBuffer64.BYTE_SIZE);
                float revZ = VisBuffer64.unpackRevZ(packed);
                img.setRGB(x, imgY, depthToArgb(revZ));
            }
        }
        return img;
    }

    /** Decodes tile-subblock-swizzled {@link VisBuffer64} stream routing (Stream 0=green, Stream 1=amber, Stream 2=cyan). */
    public static BufferedImage decodeVisStreamImage(byte[] visBytes, int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        ByteBuffer bb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        int maxEntries = visBytes.length / VisBuffer64.BYTE_SIZE;
        boolean swizzled = isTileSwizzledVisBuffer(visBytes.length, width, height);
        for (int gpuY = 0; gpuY < height; gpuY++) {
            int imgY = height - 1 - gpuY;
            for (int x = 0; x < width; x++) {
                int idx = swizzled ? VisBuffer64.tileSubblockIndex(x, gpuY, width) : (gpuY * width + x);
                if (idx < 0 || idx >= maxEntries) {
                    continue;
                }
                long packed = bb.getLong(idx * VisBuffer64.BYTE_SIZE);
                if (VisBuffer64.isSkyVis(packed)) {
                    img.setRGB(x, imgY, SKY_VIS_ARGB);
                    continue;
                }
                int stream = PrimId.streamType(VisBuffer64.unpackPrimId(packed));
                int color = switch (stream) {
                    case PrimId.STREAM_STATIC_VOXEL_8B -> STREAM0_VOXEL_ARGB;
                    case PrimId.STREAM_STATIC_GENERAL_80B -> STREAM1_GENERAL_ARGB;
                    case PrimId.STREAM_DYNAMIC_GENERAL_80B -> STREAM2_DYNAMIC_ARGB;
                    default -> MAGENTA_ARGB;
                };
                img.setRGB(x, imgY, color);
            }
        }
        return img;
    }

    /**
     * Decodes a snapshot's World color ({@link CaptureStage#AFTER_TRANSLUCENT}) and, when
     * {@code includeHand} is enabled and {@link CaptureStage#AFTER_HAND} is present, alpha-composites
     * the Hand sub-frame over it matching Renderpearl's premultiplied-alpha resolve blend.
     */
    public static BufferedImage decodeCompositedColorImage(CaptureSnapshot snapshot, boolean includeHand) {
        if (snapshot == null) {
            return null;
        }
        byte[] worldBytes = snapshot.stageColor(CaptureStage.AFTER_TRANSLUCENT);
        byte[] handBytes = includeHand ? snapshot.stageColor(CaptureStage.AFTER_HAND) : null;
        BufferedImage worldImg = (worldBytes != null && worldBytes.length > 0)
                ? decodeColorImage(worldBytes, snapshot.width(), snapshot.height(), snapshot.colorPrecision())
                : null;
        if (handBytes != null && handBytes.length > 0) {
            BufferedImage handImg = decodeColorImage(
                    handBytes, snapshot.width(), snapshot.height(), snapshot.colorPrecision());
            return compositePremultipliedOver(worldImg, handImg);
        }
        return worldImg;
    }

    /**
     * Alpha-composites a premultiplied-alpha overlay image (such as {@link CaptureStage#AFTER_HAND})
     * over {@code base} (such as {@link CaptureStage#AFTER_TRANSLUCENT}), matching Renderpearl's
     * {@code TRANSLUCENT_PREMULTIPLIED_ALPHA} resolve blend ({@code src + dst * (1 - srcA)}).
     */
    public static BufferedImage compositePremultipliedOver(BufferedImage base, BufferedImage overlay) {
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
                    int r = Math.clamp(((src >>> 16) & 0xFF) + Math.round(((dst >>> 16) & 0xFF) * invA), 0, 255);
                    int g = Math.clamp(((src >>> 8) & 0xFF) + Math.round(((dst >>> 8) & 0xFF) * invA), 0, 255);
                    int b = Math.clamp((src & 0xFF) + Math.round((dst & 0xFF) * invA), 0, 255);
                    int a = Math.clamp(srcA + Math.round(dstA * invA), 0, 255);
                    out.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
                }
            }
        }
        return out;
    }

    /** Composes labeled multi-view debug captures into a clean contact-sheet grid PNG. */
    public static BufferedImage composeViewGrid(Map<String, BufferedImage> labeledViews) {
        if (labeledViews == null || labeledViews.isEmpty()) {
            return new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        }
        List<Map.Entry<String, BufferedImage>> entries = new ArrayList<>(labeledViews.entrySet());
        int count = entries.size();
        int cols = count <= 2 ? count : (count <= 4 ? 2 : 3);
        int rows = (count + cols - 1) / cols;
        int cellW = Math.min(640, Math.max(1, entries.getFirst().getValue().getWidth()));
        int cellH = Math.max(1, Math.round(entries.getFirst().getValue().getHeight() * (cellW / (float) Math.max(1, entries.getFirst().getValue().getWidth()))));
        int pad = 6;
        int labelH = 22;
        int totalW = cols * cellW + (cols + 1) * pad;
        int totalH = rows * (cellH + labelH) + (rows + 1) * pad;

        BufferedImage grid = new BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = grid.createGraphics();
        try {
            g.setColor(new Color(SHEET_BG_ARGB, true));
            g.fillRect(0, 0, totalW, totalH);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
            for (int i = 0; i < count; i++) {
                int col = i % cols;
                int row = i / cols;
                int x = pad + col * (cellW + pad);
                int y = pad + row * (cellH + labelH + pad);
                Map.Entry<String, BufferedImage> e = entries.get(i);
                g.setColor(new Color(0xFF10141C, true));
                g.fillRect(x, y, cellW, labelH);
                g.setColor(Color.WHITE);
                g.drawString(e.getKey(), x + 6, y + 16);
                g.drawImage(e.getValue(), x, y + labelH, cellW, cellH, null);
            }
        } finally {
            g.dispose();
        }
        return grid;
    }

    private static boolean isTileSwizzledVisBuffer(int byteLength, int width, int height) {
        long tilesX = (width + 31L) >>> 5;
        long tilesY = (height + 31L) >>> 5;
        long swizzledBytes = tilesX * tilesY * 1024L * VisBuffer64.BYTE_SIZE;
        return byteLength >= swizzledBytes;
    }

    /** Packs all {@code R32_SFLOAT} Hi-Z mip levels into a single contact sheet image. */
    public static BufferedImage decodeHiZMipContactSheet(byte[] raw, int width, int height, int mipLevels) {
        int safeMips = Math.max(1, mipLevels);
        int rightWidth = safeMips > 1 ? ViewportSizing.mipDim(width, 1) : 0;
        int sheetW = width + (rightWidth > 0 ? 2 + rightWidth : 0);
        int rightHeight = 0;
        for (int m = 1; m < safeMips; m++) {
            rightHeight += ViewportSizing.mipDim(height, m) + 1;
        }
        int sheetH = Math.max(height, rightHeight);

        BufferedImage sheet = new BufferedImage(sheetW, sheetH, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < sheetH; y++) {
            for (int x = 0; x < sheetW; x++) {
                sheet.setRGB(x, y, SHEET_BG_ARGB);
            }
        }

        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int byteOffset = 0;
        int curRightY = 0;
        for (int m = 0; m < safeMips; m++) {
            int mw = ViewportSizing.mipDim(width, m);
            int mh = ViewportSizing.mipDim(height, m);
            int dstX = (m == 0) ? 0 : (width + 2);
            int dstY = (m == 0) ? 0 : curRightY;
            for (int gpuY = 0; gpuY < mh; gpuY++) {
                int imgY = mh - 1 - gpuY;
                for (int x = 0; x < mw; x++) {
                    if (byteOffset + Float.BYTES <= raw.length) {
                        float d = bb.getFloat(byteOffset);
                        sheet.setRGB(dstX + x, dstY + imgY, depthToArgb(d));
                    }
                    byteOffset += Float.BYTES;
                }
            }
            if (m > 0) {
                curRightY += mh + 1;
            }
        }
        return sheet;
    }

    /** Formats separated Phase 1 &amp; Phase 2 counters, indirect args, and tile percentiles as JSON. */
    public static String formatCountersJson(CaptureSnapshot snap) {
        int tilesX = Math.max(1, (snap.width() + 31) / 32);
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\n");
        sb.append("  \"label\": ").append(jsonString(snap.label())).append(",\n");
        sb.append("  \"preset\": ").append(jsonString(snap.preset().name())).append(",\n");
        sb.append("  \"captureFrameIndex\": ").append(snap.captureFrameIndex()).append(",\n");
        sb.append("  \"viewport\": {\"width\": ").append(snap.width())
                .append(", \"height\": ").append(snap.height()).append("},\n");
        sb.append("  \"colorPrecision\": ").append(jsonString(snap.colorPrecision().name())).append(",\n");
        sb.append("  \"hiZMipCount\": ").append(snap.hiZMipCount()).append(",\n");
        sb.append("  \"phase2Executed\": ").append(snap.phase2Executed()).append(",\n");
        sb.append("  \"handCaptured\": ").append(snap.handCaptured()).append(",\n");
        sb.append("  \"phase1\": ");
        appendPhaseStatsJson(sb, snap.phase1Buffers(), tilesX);
        sb.append(",\n");
        sb.append("  \"phase2\": ");
        appendPhaseStatsJson(sb, snap.phase2Buffers(), tilesX);
        sb.append(",\n");
        sb.append("  \"hand\": ");
        appendPhaseStatsJson(sb, snap.handBuffers(), tilesX);
        sb.append(",\n");
        sb.append("  \"worldSubPassTimingsMs\": ");
        appendTimingsMapJson(sb, snap.worldSubPassTimingsMs());
        sb.append(",\n");
        sb.append("  \"handSubPassTimingsMs\": ");
        appendTimingsMapJson(sb, snap.handSubPassTimingsMs());
        sb.append("\n}\n");
        return sb.toString();
    }

    private static void appendTimingsMapJson(StringBuilder sb, Map<String, Double> timings) {
        if (timings == null || timings.isEmpty()) {
            sb.append("null");
            return;
        }
        sb.append("{\n");
        int i = 0;
        for (Map.Entry<String, Double> e : timings.entrySet()) {
            if (i++ > 0) {
                sb.append(",\n");
            }
            sb.append("    ").append(jsonString(e.getKey())).append(": ")
                    .append(String.format(Locale.ROOT, "%.4f", e.getValue()));
        }
        sb.append("\n  }");
    }

    private static void appendPhaseStatsJson(
            StringBuilder sb, Map<EngineGraphResource, byte[]> buffers, int tilesX) {
        if (buffers == null || buffers.isEmpty()) {
            sb.append("null");
            return;
        }
        sb.append("{\n");
        byte[] setupBytes = buffers.get(EngineGraphResource.SETUP_COUNT_BUF);
        int setupTotal = readIntLE(setupBytes, 0, 0);
        int phase1Watermark = readIntLE(setupBytes, 4, 0);
        sb.append("    \"setupTotalQuads\": ").append(Integer.toUnsignedLong(setupTotal)).append(",\n");
        sb.append("    \"phase1Watermark\": ").append(Integer.toUnsignedLong(phase1Watermark)).append(",\n");

        byte[] occludedBytes = buffers.get(EngineGraphResource.OCCLUDED_LIST);
        int occludedCount = readIntLE(occludedBytes, 0, 0);
        sb.append("    \"occludedSectionCount\": ").append(Integer.toUnsignedLong(occludedCount)).append(",\n");

        sb.append("    \"indirectArgs\": ");
        appendIndirectArgsJson(sb, buffers.get(EngineGraphResource.INDIRECT_ARGS));
        sb.append(",\n");

        sb.append("    \"diagCounters\": ");
        appendDiagCountersJson(sb, buffers.get(EngineGraphResource.DIAG_COUNTERS));
        sb.append(",\n");

        sb.append("    \"tileTotalCounts\": ");
        appendTileStatsJson(sb, buffers.get(EngineGraphResource.TILE_TOTAL_COUNTS), tilesX);
        sb.append("\n  }");
    }

    private static void appendIndirectArgsJson(StringBuilder sb, byte[] bytes) {
        if (bytes == null || bytes.length < 16) {
            sb.append("[]");
            return;
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int slots = Math.min(16, bytes.length / 16);
        sb.append("[");
        for (int s = 0; s < slots; s++) {
            if (s > 0) {
                sb.append(", ");
            }
            int off = s * 16;
            sb.append("{\"slot\": ").append(s)
                    .append(", \"gx\": ").append(Integer.toUnsignedLong(bb.getInt(off)))
                    .append(", \"gy\": ").append(Integer.toUnsignedLong(bb.getInt(off + 4)))
                    .append(", \"gz\": ").append(Integer.toUnsignedLong(bb.getInt(off + 8)))
                    .append("}");
        }
        sb.append("]");
    }

    private static void appendDiagCountersJson(StringBuilder sb, byte[] bytes) {
        if (bytes == null || bytes.length < GpuDiagnosticCountersLayout.BYTE_SIZE) {
            sb.append("null");
            return;
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        GpuDiagnosticCountersLayout.GpuDiagnosticCounters c = GpuDiagnosticCountersLayout.readFrom(bb, 0);
        sb.append("{")
                .append("\"visibleSections\": ").append(c.visibleSections())
                .append(", \"culledSections\": ").append(c.culledSections())
                .append(", \"hiZCulledSections\": ").append(c.hiZCulledSections())
                .append(", \"hiZResurrectedSections\": ").append(c.hiZResurrectedSections())
                .append(", \"binnedQuads\": ").append(c.binnedQuads())
                .append(", \"rasterizedQuads\": ").append(c.rasterizedQuads())
                .append(", \"microRasterizedQuads\": ").append(c.microRasterizedQuads())
                .append(", \"cutoutMaskHits\": ").append(c.cutoutMaskHits())
                .append(", \"activeTiles\": ").append(c.activeTiles())
                .append(", \"maxTileQuads\": ").append(c.maxTileQuads())
                .append(", \"heaviestTileId\": ").append(c.heaviestTileId())
                .append(", \"setupOverflows\": ").append(c.setupOverflows())
                .append(", \"binIndexOverflows\": ").append(c.binIndexOverflows())
                .append("}");
    }

    private static void appendTileStatsJson(StringBuilder sb, byte[] bytes, int tilesX) {
        if (bytes == null || bytes.length < 4) {
            sb.append("null");
            return;
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = bytes.length / 4;
        int[] nonZero = new int[count];
        int nzCount = 0;
        int generalTiles = 0;
        int microTiles = 0;
        int cutoutTiles = 0;
        long sum = 0L;
        List<int[]> topTiles = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int raw = bb.getInt(i * 4);
            if ((raw & TILE_FLAG_HAS_GENERAL) != 0) {
                generalTiles++;
            }
            if ((raw & TILE_FLAG_HAS_MICRO) != 0) {
                microTiles++;
            }
            if ((raw & TILE_FLAG_HAS_CUTOUT) != 0) {
                cutoutTiles++;
            }
            int v = raw & TILE_COUNT_MASK;
            if (v > 0) {
                nonZero[nzCount++] = v;
                sum += v;
                topTiles.add(new int[]{i, v});
            }
        }
        Arrays.sort(nonZero, 0, nzCount);
        topTiles.sort(Comparator.comparingInt((int[] a) -> a[1]).reversed());
        int min = nzCount > 0 ? nonZero[0] : 0;
        int p50 = percentile(nonZero, nzCount, 0.50);
        int p90 = percentile(nonZero, nzCount, 0.90);
        int p99 = percentile(nonZero, nzCount, 0.99);
        int max = nzCount > 0 ? nonZero[nzCount - 1] : 0;

        sb.append("{\"totalTiles\": ").append(count)
                .append(", \"nonZeroTiles\": ").append(nzCount)
                .append(", \"generalTiles\": ").append(generalTiles)
                .append(", \"microTiles\": ").append(microTiles)
                .append(", \"cutoutTiles\": ").append(cutoutTiles)
                .append(", \"sum\": ").append(sum)
                .append(", \"min\": ").append(min)
                .append(", \"p50\": ").append(p50)
                .append(", \"p90\": ").append(p90)
                .append(", \"p99\": ").append(p99)
                .append(", \"max\": ").append(max)
                .append(", \"heaviestTiles\": [");
        int limit = Math.min(5, topTiles.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            int tileId = topTiles.get(i)[0];
            int quads = topTiles.get(i)[1];
            sb.append("{\"tileId\": ").append(tileId)
                    .append(", \"tx\": ").append(tileId % tilesX)
                    .append(", \"ty\": ").append(tileId / tilesX)
                    .append(", \"quadCount\": ").append(quads).append("}");
        }
        sb.append("]}");
    }

    private static String formatRawSliceJson(CaptureSnapshot snap) {
        byte[] raw = snap.rawSliceBytes();
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int previewInts = Math.min(64, raw.length / 4);
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        sb.append("  \"passId\": ").append(jsonString(snap.rawSlicePassId())).append(",\n");
        sb.append("  \"resource\": ").append(jsonString(
                snap.rawSliceResource() != null ? snap.rawSliceResource().name() : "")).append(",\n");
        sb.append("  \"byteOffset\": ").append(snap.rawSliceByteOffset()).append(",\n");
        sb.append("  \"byteLength\": ").append(raw.length).append(",\n");
        sb.append("  \"uint32Preview\": [");
        for (int i = 0; i < previewInts; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(Integer.toUnsignedLong(bb.getInt(i * 4)));
        }
        sb.append("]\n}\n");
        return sb.toString();
    }

    private static int depthToArgb(float depth) {
        if (!Float.isFinite(depth) || depth <= 0.0f) {
            return MAGENTA_ARGB;
        }
        float clamped = Math.min(1.0f, depth);
        int g = Math.clamp((int) Math.round(16.0 + Math.pow(clamped, 0.25) * 239.0), 16, 255);
        return 0xFF000000 | (g << 16) | (g << 8) | g;
    }

    private static int hashPrimIdToArgb(int primId) {
        int stream = PrimId.streamType(primId);
        int h = primId * 0x45D9F3B;
        h = (h ^ (h >>> 16)) * 0x45D9F3B;
        h ^= (h >>> 16);
        int r = 64 + ((h) & 0xBF);
        int g = 64 + ((h >>> 8) & 0xBF);
        int b = 64 + ((h >>> 16) & 0xBF);
        if (stream == PrimId.STREAM_STATIC_GENERAL_80B) {
            g = Math.min(255, g + 32);
        } else if (stream == PrimId.STREAM_DYNAMIC_GENERAL_80B) {
            r = Math.min(255, r + 32);
        }
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int percentile(int[] sorted, int count, double p) {
        if (count <= 0) {
            return 0;
        }
        int idx = Math.clamp((int) Math.floor((count - 1) * p), 0, count - 1);
        return sorted[idx];
    }

    private static float toneMapHalf(short halfBits) {
        float v = Float.float16ToFloat(halfBits);
        if (!Float.isFinite(v) || v <= 0.0f) {
            return 0.0f;
        }
        return v / (1.0f + v);
    }

    private static float clamp01(float v) {
        if (!Float.isFinite(v)) {
            return 0.0f;
        }
        return Math.clamp(v, 0.0f, 1.0f);
    }

    private static int toByte(float v) {
        return Math.clamp(Math.round(v * 255.0f), 0, 255);
    }

    private static int readIntLE(byte[] bytes, int offset, int fallback) {
        if (bytes == null || offset + 4 > bytes.length) {
            return fallback;
        }
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(offset);
    }

    private static String jsonString(String s) {
        if (s == null) {
            return "\"\"";
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
