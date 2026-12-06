package dev.voxelc.adapter.automation;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link GoldenBaselineStore} verifying save/load round-trip of color PNG,
 * optional {@code R32_SFLOAT} depth binary, metadata, and {@code .golden-keep} marker.
 */
final class GoldenBaselineStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void savesAndLoadsNamedGoldenBaselineWithColorDepthAndKeepMarker() throws Exception {
        GoldenBaselineStore store = new GoldenBaselineStore(tempDir);
        BufferedImage color = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        color.setRGB(2, 1, 0xFF336699);
        float[] depth = new float[16];
        depth[1 * 4 + 2] = 0.875f;

        Path dir = store.save("station_1_darkroom", color, depth);
        assertTrue(Files.isRegularFile(dir.resolve(".golden-keep")));
        assertTrue(store.listNames().contains("station_1_darkroom"));

        GoldenBaselineStore.GoldenBaseline loaded = store.load("station_1_darkroom");
        assertNotNull(loaded);
        assertEquals(4, loaded.color().getWidth());
        assertEquals(4, loaded.color().getHeight());
        assertEquals(0xFF336699, loaded.color().getRGB(2, 1));
        assertNotNull(loaded.depth());
        assertArrayEquals(depth, loaded.depth(), 1e-6f);
    }
}
