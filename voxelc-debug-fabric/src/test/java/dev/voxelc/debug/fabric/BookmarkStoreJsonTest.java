package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.visibility.RenderDebugFilter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BookmarkStoreJsonTest {

    @Test
    void persistsReadsListsAndDeletesBookmarksCleanly(@TempDir Path gameDir) throws Exception {
        BookmarkStore store = new BookmarkStore(gameDir);
        assertTrue(store.listAll().isEmpty());

        PoseLockState.PoseSpec pose =
                new PoseLockState.PoseSpec(
                        12.5,
                        -58.0,
                        4.25,
                        135.0f,
                        -10.5f,
                        70,
                        "FIRST_PERSON",
                        6_000L,
                        "clear",
                        true,
                        3.5f);
        BookmarkStore.SceneBookmark saved =
                new BookmarkStore.SceneBookmark(
                        "ao_corner_bug", "Concave AO corner", pose, "minecraft:torch");
        store.put(saved);

        Path jsonFile = BookmarkStore.bookmarksFilePath(gameDir);
        assertTrue(Files.isRegularFile(jsonFile));

        // Reload from disk with a brand-new BookmarkStore instance
        BookmarkStore reloaded = new BookmarkStore(gameDir);
        Optional<BookmarkStore.SceneBookmark> found = reloaded.get("ao_corner_bug");
        assertTrue(found.isPresent());
        assertNull(
                found.get().inspectionState(),
                "Legacy bookmarks without inspectionState must remain null");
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
        List<RenderTestbenchBuilder.PresetBookmark> presets =
                bp.stations().stream()
                        .map(s ->
                                new RenderTestbenchBuilder.PresetBookmark(
                                        s.bookmarkId(),
                                        s.description(),
                                        PoseLockState.PoseSpec.simple(
                                                s.camDx(),
                                                s.camDy(),
                                                s.camDz(),
                                                s.camYaw(),
                                                s.camPitch()),
                                        s.heldItemSpec()))
                        .toList();
        reloaded.registerPresets(presets);
        assertEquals(6, reloaded.listAll().size());

        assertTrue(reloaded.delete("ao_corner_bug"));
        assertFalse(reloaded.delete("ao_corner_bug"));
        assertEquals(5, new BookmarkStore(gameDir).listAll().size());
    }

    @Test
    void roundTripsInspectionStateAndLoadsLegacyBookmarksWithoutInspectionState(
            @TempDir Path gameDir) throws Exception {
        Path file = BookmarkStore.bookmarksFilePath(gameDir);
        Files.createDirectories(file.getParent());
        String legacyJson =
                """
                {
                  "bookmarks": [
                    {
                      "id": "legacy_overlook",
                      "description": "Pre-F6-fix bookmark",
                      "heldItemSpec": "minecraft:spyglass",
                      "pose": {
                        "x": 0.5,
                        "y": 118.0,
                        "z": 0.5,
                        "yaw": 35.0,
                        "pitch": 14.0,
                        "fov": 70,
                        "cameraType": "FIRST_PERSON",
                        "timeOfDay": 6000,
                        "weather": "clear",
                        "tickFreeze": true,
                        "frozenElapsedSeconds": 0.0
                      }
                    }
                  ]
                }
                """;
        Files.writeString(file, legacyJson, StandardCharsets.UTF_8);

        BookmarkStore store = new BookmarkStore(gameDir);
        BookmarkStore.SceneBookmark legacy = store.get("legacy_overlook").orElseThrow();
        assertNull(legacy.inspectionState());
        assertEquals(0.5, legacy.pose().x(), 1e-6);
        assertEquals(118.0, legacy.pose().y(), 1e-6);
        assertEquals("minecraft:spyglass", legacy.heldItemSpec());

        PoseLockState.PoseSpec anchor = PoseLockState.PoseSpec.simple(0.5, 118.0, 0.5, 15.0f, 5.0f);
        PoseLockState.PoseSpec camView =
                PoseLockState.PoseSpec.simple(448.1, -237.02, 66.1, -120.5f, -45.1f);
        BookmarkStore.FreeCamPose fcPose =
                new BookmarkStore.FreeCamPose(448.1, -235.4, 66.1, -120.5f, -45.1f, 96.0);
        RenderDebugFilter filter = new RenderDebugFilter(0b01100, false, true, true, false);
        BookmarkStore.InspectionState ins =
                new BookmarkStore.InspectionState(
                        anchor,
                        true,
                        true,
                        fcPose,
                        BookmarkStore.RenderFilterSpec.fromFilter(filter));
        store.put(
                new BookmarkStore.SceneBookmark(
                        "quick_freecam_void",
                        "Saved in-game (FreeCam)",
                        camView,
                        "minecraft:air",
                        ins));

        BookmarkStore reloaded = new BookmarkStore(gameDir);
        BookmarkStore.SceneBookmark loaded = reloaded.get("quick_freecam_void").orElseThrow();
        assertNotNull(loaded.inspectionState());
        BookmarkStore.InspectionState loadedIns = loaded.inspectionState();
        assertEquals(0.5, loadedIns.playerAnchorPose().x(), 1e-6);
        assertEquals(118.0, loadedIns.playerAnchorPose().y(), 1e-6);
        assertEquals(0.5, loadedIns.playerAnchorPose().z(), 1e-6);
        assertTrue(loadedIns.streamingFrozen());
        assertTrue(loadedIns.freecamEnabled());
        assertNotNull(loadedIns.freecamPose());
        assertEquals(448.1, loadedIns.freecamPose().x(), 1e-6);
        assertEquals(-235.4, loadedIns.freecamPose().y(), 1e-6);
        assertEquals(66.1, loadedIns.freecamPose().z(), 1e-6);
        assertEquals(-120.5f, loadedIns.freecamPose().yaw(), 1e-4f);
        assertEquals(-45.1f, loadedIns.freecamPose().pitch(), 1e-4f);
        assertEquals(96.0, loadedIns.freecamPose().speed(), 1e-6);
        assertEquals(filter, loadedIns.renderDebugFilter().toFilter());
    }
}
