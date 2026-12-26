package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link CaptureDirectoryManager} verifying bounded ring retention and strict
 * preservation of golden baseline directories.
 */
final class CaptureRingRetentionTest {

    @TempDir Path tempDir;

    @Test
    void prunesOldestScratchCapturesBeyondLimitWhilePreservingGoldens() throws Exception {
        Path goldensDir = tempDir.resolve("goldens");
        Files.createDirectories(goldensDir);
        Files.writeString(goldensDir.resolve("station1.png"), "golden");

        Path markedGolden = tempDir.resolve("20260101-000000-000_preserved");
        Files.createDirectories(markedGolden);
        Files.writeString(markedGolden.resolve(CaptureDirectoryManager.GOLDEN_KEEP_MARKER), "keep");

        CaptureDirectoryManager manager = new CaptureDirectoryManager(tempDir, 5);
        List<Path> created = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Path dir = manager.allocateCaptureDirectory("run_" + i);
            Files.writeString(dir.resolve("marker.txt"), "capture-" + i);
            created.add(dir);
            Thread.sleep(2);
        }

        // Oldest 7 scratch directories must be pruned; newest 5 must remain
        for (int i = 0; i < 7; i++) {
            assertFalse(
                    Files.exists(created.get(i)),
                    "Old scratch dir should be pruned: " + created.get(i));
        }
        for (int i = 7; i < 12; i++) {
            assertTrue(
                    Files.isDirectory(created.get(i)),
                    "Recent scratch dir must remain: " + created.get(i));
        }

        // Golden directories must NEVER be pruned
        assertTrue(Files.isDirectory(goldensDir), "goldens directory must never be pruned");
        assertTrue(Files.isRegularFile(goldensDir.resolve("station1.png")));
        assertTrue(Files.isDirectory(markedGolden), "Marked golden directory must never be pruned");
        assertEquals(5, manager.listScratchCaptures().size());
    }
}
