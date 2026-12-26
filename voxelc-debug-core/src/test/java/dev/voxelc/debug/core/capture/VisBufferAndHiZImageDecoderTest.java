package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link PassArtifactDecoder} covering VisBuffer64 pseudo-color + magenta depth/NaN
 * decoding, multi-mip Hi-Z contact sheets, HDR/LDR color stages, separated Phase 1/2 counter JSON,
 * and RAW_SLICE export.
 */
final class VisBufferAndHiZImageDecoderTest {

    private static final int MAGENTA_ARGB = 0xFFFF00FF;

    @TempDir Path tempDir;

    @Test
    void decodesStageStripVisBufferHiZContactSheetAndPhase12Counters() throws Exception {
        int width = 8;
        int height = 8;
        ViewportSizing sizing = ViewportSizing.compute(width, height, 64, 64);
        int hiZMips = sizing.hiZMipCount();

        // Build tile-subblock-swizzled VisBuffer64 (matching
        // backend_interfaces.slang::visPixelTileSubblockIndex):
        // (0,0)=sky(0), (1,0)=Stream0(revZ=0.8), (2,0)=Stream1(revZ=0.3), (3,0)=NaN depth
        byte[] visBytes = new byte[Math.toIntExact(sizing.visBufferBytes())];
        ByteBuffer vb = ByteBuffer.wrap(visBytes).order(ByteOrder.LITTLE_ENDIAN);
        vb.putLong(VisBuffer64.tileSubblockIndex(0, 0, width) * 8, VisBuffer64.EMPTY_VIS_ENTRY);
        vb.putLong(
                VisBuffer64.tileSubblockIndex(1, 0, width) * 8,
                VisBuffer64.pack(0.8f, PrimId.packStaticVoxel40(2, 7)));
        vb.putLong(
                VisBuffer64.tileSubblockIndex(2, 0, width) * 8,
                VisBuffer64.pack(0.3f, PrimId.packStaticGeneral40(5, 19)));
        vb.putLong(
                VisBuffer64.tileSubblockIndex(3, 0, width) * 8,
                VisBuffer64.packBits(0x00FF_FFFF, PrimId.packDynamic40(3)));

        // Build Hi-Z multi-mip bytes
        long hiZTotalBytes =
                FrameCaptureCommandSink.computeMipChainBytes(width, height, hiZMips, Float.BYTES);
        byte[] hiZBytes = new byte[Math.toIntExact(hiZTotalBytes)];
        ByteBuffer hb = ByteBuffer.wrap(hiZBytes).order(ByteOrder.LITTLE_ENDIAN);
        hb.putFloat(0, 0.0f); // (0,0) -> magenta
        hb.putFloat(4, 0.65f); // (1,0) -> grayscale
        hb.putFloat(8, Float.NaN); // (2,0) -> magenta

        // Build 5 stage colors (RGBA8) and depths (R32F)
        Map<CaptureStage, byte[]> colors = new EnumMap<>(CaptureStage.class);
        Map<CaptureStage, byte[]> depths = new EnumMap<>(CaptureStage.class);
        for (CaptureStage stage : CaptureStage.values()) {
            byte[] rgba = new byte[width * height * 4];
            rgba[0] = (byte) (40 + stage.ordinal() * 40);
            rgba[1] = (byte) 120;
            rgba[2] = (byte) 200;
            rgba[3] = (byte) 255;
            colors.put(stage, rgba);

            byte[] depth = new byte[width * height * 4];
            ByteBuffer db = ByteBuffer.wrap(depth).order(ByteOrder.LITTLE_ENDIAN);
            db.putFloat(0, 0.0f);
            db.putFloat(4, 0.5f);
            depths.put(stage, depth);
        }

        // Build separate Phase 1 & Phase 2 buffers (include bit-31 GENERAL & bit-29 CUTOUT flags on
        // tile counts)
        Map<EngineGraphResource, byte[]> p1 =
                buildPhaseBuffers(
                        120,
                        0,
                        12,
                        3,
                        55,
                        new int[] {10 | 0x80000000, 40 | 0x20000000, 200 | 0x40000000, 5});
        Map<EngineGraphResource, byte[]> p2 =
                buildPhaseBuffers(185, 120, 4, 1, 20, new int[] {2, 15, 30, 0});

        CaptureSnapshot snapshot =
                new CaptureSnapshot(
                        "decode-test",
                        CapturePreset.STAGE_STRIP,
                        42L,
                        width,
                        height,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        hiZMips,
                        true,
                        true,
                        colors,
                        depths,
                        visBytes,
                        hiZBytes,
                        p1,
                        p2,
                        null,
                        null,
                        0L,
                        null,
                        Map.of());

        PassArtifactDecoder.ArtifactManifest manifest =
                PassArtifactDecoder.writeArtifacts(snapshot, tempDir);

        // Verify all 5 stage color + depth PNGs exist
        for (CaptureStage stage : CaptureStage.values()) {
            Path colorPng = tempDir.resolve(stage.fileStem() + ".png");
            Path depthPng = tempDir.resolve(stage.fileStem() + "_depth.png");
            assertTrue(Files.isRegularFile(colorPng), "Missing " + colorPng);
            assertTrue(Files.isRegularFile(depthPng), "Missing " + depthPng);
        }

        // Verify vis_prim.png and vis_depth.png pixel semantics (GPU bottom-up y=0 flips to PNG
        // bottom row height-1)
        int bottomRow = height - 1;
        BufferedImage visPrim = ImageIO.read(tempDir.resolve("vis_prim.png").toFile());
        assertEquals(width, visPrim.getWidth());
        assertEquals(height, visPrim.getHeight());
        assertNotEquals(
                visPrim.getRGB(0, bottomRow),
                visPrim.getRGB(1, bottomRow),
                "Stream 0 prim must differ from sky");
        assertNotEquals(
                visPrim.getRGB(1, bottomRow),
                visPrim.getRGB(2, bottomRow),
                "Different primIds must have distinct colors");

        BufferedImage visDepth = ImageIO.read(tempDir.resolve("vis_depth.png").toFile());
        assertEquals(MAGENTA_ARGB, visDepth.getRGB(0, bottomRow), "depth == 0 must render magenta");
        assertEquals(MAGENTA_ARGB, visDepth.getRGB(3, bottomRow), "NaN depth must render magenta");
        assertNotEquals(
                MAGENTA_ARGB,
                visDepth.getRGB(1, bottomRow),
                "Valid depth > 0 must render grayscale");
        int dNear = visDepth.getRGB(1, bottomRow) & 0xFF;
        int dFar = visDepth.getRGB(2, bottomRow) & 0xFF;
        assertTrue(dNear > dFar, "Closer Reversed-Z (0.8) should be brighter than farther (0.3)");

        BufferedImage visStream = ImageIO.read(tempDir.resolve("vis_stream.png").toFile());
        assertNotEquals(
                visStream.getRGB(0, bottomRow),
                visStream.getRGB(1, bottomRow),
                "Stream 0 must differ from sky");
        assertNotEquals(
                visStream.getRGB(1, bottomRow),
                visStream.getRGB(2, bottomRow),
                "Stream 1 must differ from Stream 0");
        assertNotEquals(
                visStream.getRGB(2, bottomRow),
                visStream.getRGB(3, bottomRow),
                "Stream 2 must differ from Stream 1");

        // Verify Hi-Z contact sheet (mip0 GPU row 0 flips to PNG row height-1)
        BufferedImage hiZImg = ImageIO.read(tempDir.resolve("hiz_mips.png").toFile());
        assertTrue(hiZImg.getWidth() >= width);
        assertTrue(hiZImg.getHeight() >= height);
        assertEquals(
                MAGENTA_ARGB, hiZImg.getRGB(0, bottomRow), "Hi-Z mip0 0.0 must render magenta");
        assertEquals(
                MAGENTA_ARGB, hiZImg.getRGB(2, bottomRow), "Hi-Z mip0 NaN must render magenta");
        assertNotEquals(
                MAGENTA_ARGB,
                hiZImg.getRGB(1, bottomRow),
                "Hi-Z mip0 valid depth must render grayscale");

        // Verify separated Phase 1 & Phase 2 JSON statistics
        Path countersJson = tempDir.resolve("counters.json");
        assertTrue(Files.isRegularFile(countersJson));
        String json = Files.readString(countersJson);
        assertTrue(json.contains("\"phase1\""), json);
        assertTrue(json.contains("\"phase2\""), json);
        assertTrue(json.contains("\"setupTotalQuads\": 120"), json);
        assertTrue(json.contains("\"setupTotalQuads\": 185"), json);
        assertTrue(json.contains("\"phase1Watermark\": 120"), json);
        assertTrue(json.contains("\"occludedSectionCount\": 3"), json);
        assertTrue(json.contains("\"heaviestTiles\""), json);
        assertTrue(json.contains("\"max\": 200"), json);
        assertTrue(json.contains("\"generalTiles\": 1"), json);
        assertTrue(json.contains("\"cutoutTiles\": 1"), json);
        assertTrue(json.contains("\"microTiles\": 1"), json);
        assertTrue(manifest.writtenFiles().size() >= 15);
    }

    @Test
    void decodesRawSliceAndHdrColorStage() throws Exception {
        byte[] hdrRgba = new byte[2 * 2 * 8];
        ByteBuffer hb = ByteBuffer.wrap(hdrRgba).order(ByteOrder.LITTLE_ENDIAN);
        hb.putShort(0, Float.floatToFloat16(1.0f));
        hb.putShort(2, Float.floatToFloat16(0.5f));
        hb.putShort(4, Float.floatToFloat16(0.0f));
        hb.putShort(6, Float.floatToFloat16(1.0f));

        byte[] raw = new byte[16];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1234).putFloat(4, 0.75f);

        CaptureSnapshot snap =
                new CaptureSnapshot(
                        "raw-hdr",
                        CapturePreset.RAW_SLICE,
                        7L,
                        2,
                        2,
                        ComputeOutputTarget.ColorPrecision.HDR_RGBA16F,
                        1,
                        false,
                        false,
                        Map.of(CaptureStage.AFTER_TRANSLUCENT, hdrRgba),
                        Map.of(),
                        null,
                        null,
                        Map.of(),
                        Map.of(),
                        "phase1_tile_scatter",
                        EngineGraphResource.TILE_TOTAL_COUNTS,
                        16L,
                        raw,
                        Map.of());

        PassArtifactDecoder.writeArtifacts(snap, tempDir);
        assertTrue(Files.isRegularFile(tempDir.resolve("raw_slice.bin")));
        assertTrue(Files.isRegularFile(tempDir.resolve("raw_slice.json")));
        assertTrue(Files.readString(tempDir.resolve("raw_slice.json")).contains("1234"));

        BufferedImage hdrImg = ImageIO.read(tempDir.resolve("4_after_translucent.png").toFile());
        // GPU row 0 flips to PNG bottom row (height - 1 = 1); PNG top row (0) stays black
        int rgb = hdrImg.getRGB(0, 1);
        int r = (rgb >>> 16) & 0xFF;
        int g = (rgb >>> 8) & 0xFF;
        int b = rgb & 0xFF;
        assertTrue(
                r > g && g > b && b == 0,
                "HDR RGBA16F GPU row 0 must decode at PNG bottom row with R > G > B == 0");
        assertEquals(
                0,
                hdrImg.getRGB(0, 0) & 0x00FFFFFF,
                "PNG top row must correspond to GPU top row (unpopulated=0)");
    }

    @Test
    void compositesPremultipliedHandOverlayOverWorldColor() {
        BufferedImage world = new BufferedImage(3, 1, BufferedImage.TYPE_INT_ARGB);
        world.setRGB(0, 0, 0xFF204080); // sky/world
        world.setRGB(1, 0, 0xFF204080); // covered by opaque hand
        world.setRGB(2, 0, 0xFF0000C8); // covered by 50% premultiplied red hand

        BufferedImage hand = new BufferedImage(3, 1, BufferedImage.TYPE_INT_ARGB);
        hand.setRGB(0, 0, 0x00000000); // transparent hand bg -> preserves world
        hand.setRGB(1, 0, 0xFFA0B0C0); // opaque hand -> replaces world
        hand.setRGB(2, 0, 0x80640000); // premultiplied (r=100, a=128) over (b=200, a=255)

        BufferedImage out = PassArtifactDecoder.compositePremultipliedOver(world, hand);
        assertEquals(0xFF204080, out.getRGB(0, 0), "Transparent hand pixel must preserve world");
        assertEquals(0xFFA0B0C0, out.getRGB(1, 0), "Opaque hand pixel must replace world");
        int blended = out.getRGB(2, 0);
        assertEquals(255, (blended >>> 24) & 0xFF);
        assertEquals(100, (blended >>> 16) & 0xFF);
        assertEquals(0, (blended >>> 8) & 0xFF);
        assertEquals(
                100,
                blended & 0xFF,
                "Premultiplied blend must attenuate dst blue by (1 - 128/255)");
    }

    private static Map<EngineGraphResource, byte[]> buildPhaseBuffers(
            int setupTotal,
            int watermark,
            int gx0,
            int occludedCount,
            int visibleSections,
            int[] tileCounts) {
        Map<EngineGraphResource, byte[]> map = new EnumMap<>(EngineGraphResource.class);

        byte[] setup = new byte[8];
        ByteBuffer.wrap(setup)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0, setupTotal)
                .putInt(4, watermark);
        map.put(EngineGraphResource.SETUP_COUNT_BUF, setup);

        byte[] indirect = new byte[16 * 6];
        ByteBuffer ib = ByteBuffer.wrap(indirect).order(ByteOrder.LITTLE_ENDIAN);
        ib.putInt(0, gx0).putInt(4, 1).putInt(8, 1).putInt(12, 0);
        map.put(EngineGraphResource.INDIRECT_ARGS, indirect);

        byte[] occluded = new byte[16];
        ByteBuffer.wrap(occluded).order(ByteOrder.LITTLE_ENDIAN).putInt(0, occludedCount);
        map.put(EngineGraphResource.OCCLUDED_LIST, occluded);

        byte[] diag = new byte[GpuDiagnosticCountersLayout.BYTE_SIZE];
        ByteBuffer db = ByteBuffer.wrap(diag).order(ByteOrder.LITTLE_ENDIAN);
        GpuDiagnosticCountersLayout.writeClearInitialState(db, 0);
        db.putInt(GpuDiagnosticCountersLayout.IDX_VISIBLE_SECTIONS * 4, visibleSections);
        map.put(EngineGraphResource.DIAG_COUNTERS, diag);

        byte[] tiles = new byte[tileCounts.length * 4];
        ByteBuffer tb = ByteBuffer.wrap(tiles).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < tileCounts.length; i++) {
            tb.putInt(i * 4, tileCounts[i]);
        }
        map.put(EngineGraphResource.TILE_TOTAL_COUNTS, tiles);
        return map;
    }
}
