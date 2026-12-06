package dev.voxelc.adapter.automation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BookmarkStoreJsonTest {

    @Test
    void persistsReadsListsAndDeletesBookmarksCleanly(@TempDir Path gameDir) throws Exception {
        BookmarkStore store = new BookmarkStore(gameDir);
        assertTrue(store.listAll().isEmpty());

        PoseLockState.PoseSpec pose = new PoseLockState.PoseSpec(
                12.5, -58.0, 4.25, 135.0f, -10.5f, 70, "FIRST_PERSON", 6_000L, "clear", true, 3.5f);
        BookmarkStore.SceneBookmark saved = new BookmarkStore.SceneBookmark(
                "ao_corner_bug", "Concave AO corner", pose, "minecraft:torch");
        store.put(saved);

        Path jsonFile = BookmarkStore.bookmarksFilePath(gameDir);
        assertTrue(Files.isRegularFile(jsonFile));

        // Reload from disk with a brand-new BookmarkStore instance
        BookmarkStore reloaded = new BookmarkStore(gameDir);
        Optional<BookmarkStore.SceneBookmark> found = reloaded.get("ao_corner_bug");
        assertTrue(found.isPresent());
        assertEquals("Concave AO corner", found.get().description());
        assertEquals(12.5, found.get().pose().x(), 1e-6);
        assertEquals(135.0f, found.get().pose().yaw(), 1e-6f);
        assertEquals(-10.5f, found.get().pose().pitch(), 1e-6f);
        assertEquals(6_000L, found.get().pose().timeOfDay());
        assertEquals("clear", found.get().pose().weather());
        assertEquals(Boolean.TRUE, found.get().pose().tickFreeze());
        assertEquals(3.5f, found.get().pose().frozenElapsedSeconds(), 1e-6f);
        assertEquals("minecraft:torch", found.get().heldItemSpec());

        // Register all 5 testbench preset bookmarks
        RenderTestbenchBuilder.Blueprint bp = RenderTestbenchBuilder.createDefaultBlueprint();
        List<RenderTestbenchBuilder.PresetBookmark> presets = bp.stations().stream()
                .map(s -> new RenderTestbenchBuilder.PresetBookmark(
                        s.bookmarkId(), s.description(),
                        PoseLockState.PoseSpec.simple(s.camDx(), s.camDy(), s.camDz(), s.camYaw(), s.camPitch()),
                        s.heldItemSpec()))
                .toList();
        reloaded.registerPresets(presets);
        assertEquals(6, reloaded.listAll().size());

        assertTrue(reloaded.delete("ao_corner_bug"));
        assertFalse(reloaded.delete("ao_corner_bug"));
        assertEquals(5, new BookmarkStore(gameDir).listAll().size());
    }
}
