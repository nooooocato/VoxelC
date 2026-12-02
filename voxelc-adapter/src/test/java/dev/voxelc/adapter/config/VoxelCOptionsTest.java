package dev.voxelc.adapter.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

        String text = Files.readString(file);
        assertTrue(text.contains("mesherThreads:3"));
        assertTrue(text.contains("maxQueuedSections:1024"));
    }

    @Test
    void parsesValidAndMalformedEntriesAndClampsRanges(@TempDir Path gameDir) throws Exception {
        Path file = gameDir.resolve(VoxelCOptions.FILE_NAME);
        Files.writeString(file, """
                # VoxelC user options
                mesherThreads:5
                maxQueuedSections=2048
                unknownKey:abc
                malformedLineWithoutSeparator
                """);

        VoxelCOptions options = VoxelCOptions.loadOrCreate(gameDir, 16, null);
        assertEquals(5, options.mesherThreads());
        assertEquals(4, options.backgroundMesherThreads());
        assertEquals(1, options.priorityMesherThreads());
        assertEquals(2048, options.maxQueuedSections());

        Files.writeString(file, """
                mesherThreads:999
                maxQueuedSections:10
                """);
        VoxelCOptions clamped = VoxelCOptions.loadOrCreate(gameDir, 8, null);
        assertEquals(8, clamped.mesherThreads(), "mesherThreads must clamp to availableProcessors");
        assertEquals(VoxelCOptions.MIN_QUEUED_SECTIONS, clamped.maxQueuedSections());
    }

    @Test
    void systemPropertyOverridesFileValue(@TempDir Path gameDir) throws Exception {
        Path file = gameDir.resolve(VoxelCOptions.FILE_NAME);
        Files.writeString(file, "mesherThreads:6\n");

        VoxelCOptions overridden = VoxelCOptions.loadOrCreate(gameDir, 16, "2");
        assertEquals(2, overridden.mesherThreads());
        assertEquals(1, overridden.backgroundMesherThreads());
        assertEquals(1, overridden.priorityMesherThreads());
    }

    @Test
    void handlesSingleThreadBudgetGracefully(@TempDir Path gameDir) {
        VoxelCOptions single = VoxelCOptions.loadOrCreate(gameDir, 4, "1");
        assertEquals(1, single.mesherThreads());
        assertEquals(1, single.backgroundMesherThreads());
        assertEquals(1, single.priorityMesherThreads());
    }
}
