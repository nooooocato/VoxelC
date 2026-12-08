package dev.voxelc.adapter.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link VoxelCOptions} ({@code VoxelCoptions.txt} load/create/parse/clamp).
 */
final class VoxelCOptionsTest {

    @Test
    void createsDefaultOptionsFileWhenMissing(@TempDir Path gameDir) throws Exception {
        VoxelCOptions options = VoxelCOptions.loadOrCreate(gameDir, 16, null);

        Path file = gameDir.resolve(VoxelCOptions.FILE_NAME);
        assertEquals("VoxelCoptions.txt", VoxelCOptions.FILE_NAME);
        assertTrue(Files.isRegularFile(file), "VoxelCoptions.txt should be created automatically");
        assertEquals(VoxelCOptions.DEFAULT_MESHER_THREADS, options.mesherThreads());
        assertEquals(3, options.mesherThreads());
        assertEquals(2, options.backgroundMesherThreads());
        assertEquals(1, options.priorityMesherThreads());
        assertEquals(VoxelCOptions.DEFAULT_MAX_QUEUED_SECTIONS, options.maxQueuedSections());
        assertEquals(VoxelCOptions.DEFAULT_TEXTURE_ENCODE_THREADS, options.textureEncodeThreads());
        assertEquals(3, options.textureEncodeThreads());
        assertTrue(options.enableStreamingTextureCompile(),
                "enableStreamingTextureCompile should default to true");

        String text = Files.readString(file);
        assertTrue(text.contains("mesherThreads:3"));
        assertTrue(text.contains("maxQueuedSections:1024"));
        assertTrue(text.contains("textureEncodeThreads:3"));
        assertTrue(text.contains("enableStreamingTextureCompile:true"));
    }

    @Test
    void parsesValidAndMalformedEntriesAndClampsRanges(@TempDir Path gameDir) throws Exception {
        Path file = gameDir.resolve(VoxelCOptions.FILE_NAME);
        Files.writeString(file, """
                # VoxelC user options
                mesherThreads:5
                maxQueuedSections=2048
                textureEncodeThreads:4
                unknownKey:abc
                malformedLineWithoutSeparator
                """);

        VoxelCOptions options = VoxelCOptions.loadOrCreate(gameDir, 16, null);
        assertEquals(5, options.mesherThreads());
        assertEquals(4, options.backgroundMesherThreads());
        assertEquals(1, options.priorityMesherThreads());
        assertEquals(2048, options.maxQueuedSections());
        assertEquals(4, options.textureEncodeThreads());

        Files.writeString(file, """
                mesherThreads:999
                maxQueuedSections:10
                textureEncodeThreads:999
                """);
        VoxelCOptions clamped = VoxelCOptions.loadOrCreate(gameDir, 8, null);
        assertEquals(8, clamped.mesherThreads(), "mesherThreads must clamp to availableProcessors");
        assertEquals(VoxelCOptions.MIN_QUEUED_SECTIONS, clamped.maxQueuedSections());
        assertEquals(8, clamped.textureEncodeThreads(), "textureEncodeThreads must clamp to availableProcessors");
    }

    @Test
    void systemPropertyOverridesFileValueAndAppendsMissingTextureThreadsOption(@TempDir Path gameDir) throws Exception {
        Path file = gameDir.resolve(VoxelCOptions.FILE_NAME);
        Files.writeString(file, "mesherThreads:6\n");

        VoxelCOptions overridden = VoxelCOptions.loadOrCreate(gameDir, 16, "2", "5");
        assertEquals(2, overridden.mesherThreads());
        assertEquals(1, overridden.backgroundMesherThreads());
        assertEquals(1, overridden.priorityMesherThreads());
        assertEquals(5, overridden.textureEncodeThreads());
        assertTrue(Files.readString(file).contains("textureEncodeThreads:3"),
                "Legacy VoxelCoptions.txt missing textureEncodeThreads should be upgraded with default");
    }

    @Test
    void handlesSingleThreadBudgetGracefully(@TempDir Path gameDir) {
        VoxelCOptions single = VoxelCOptions.loadOrCreate(gameDir, 4, "1");
        assertEquals(1, single.mesherThreads());
        assertEquals(1, single.backgroundMesherThreads());
        assertEquals(1, single.priorityMesherThreads());
    }

    @Test
    void parsesStreamingOptionAppendsOnLegacyUpgradeAndHonorsSystemPropertyOverride(@TempDir Path gameDir)
            throws Exception {
        Path file = gameDir.resolve(VoxelCOptions.FILE_NAME);
        Files.writeString(file, "mesherThreads:4\ntextureEncodeThreads:2\n");

        VoxelCOptions upgraded = VoxelCOptions.loadOrCreate(gameDir, 16, null, null, null);
        assertTrue(upgraded.enableStreamingTextureCompile());
        assertTrue(Files.readString(file).contains("enableStreamingTextureCompile:true"),
                "Legacy VoxelCoptions.txt missing enableStreamingTextureCompile should be upgraded");

        Files.writeString(file, "mesherThreads:4\ntextureEncodeThreads:2\nenableStreamingTextureCompile:false\n");
        VoxelCOptions disabledFromFile = VoxelCOptions.loadOrCreate(gameDir, 16, null, null, null);
        assertFalse(disabledFromFile.enableStreamingTextureCompile());

        VoxelCOptions overriddenTrue = VoxelCOptions.loadOrCreate(gameDir, 16, null, null, "true");
        assertTrue(overriddenTrue.enableStreamingTextureCompile());

        VoxelCOptions overriddenFalse = VoxelCOptions.loadOrCreate(gameDir, 16, null, null, "false");
        assertFalse(overriddenFalse.enableStreamingTextureCompile());
        assertEquals("voxelc.texture.streaming", VoxelCOptions.PROP_ENABLE_STREAMING_TEXTURE_COMPILE);
    }
}
