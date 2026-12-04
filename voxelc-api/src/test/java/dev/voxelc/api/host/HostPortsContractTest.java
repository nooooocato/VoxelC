package dev.voxelc.api.host;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure JDK 25 contract tests for the 4-Port host boundary ({@link HostWorldPort},
 * {@link HostModelPort}, {@link HostGraphicsPort}, {@link HostClientPort}).
 */
final class HostPortsContractTest {

    @Test
    void hostGraphicsPortDtosAndUsageBitContracts() {
        assertEquals(1 << 8, HostGraphicsPort.CUSTOM_STORAGE_IMAGE_USAGE_BIT);

        assertFalse(HostGraphicsPort.SamplerImageHandles.INVALID.isValid());
        assertFalse(new HostGraphicsPort.SamplerImageHandles(1L, 0L).isValid());
        assertFalse(new HostGraphicsPort.SamplerImageHandles(0L, 2L).isValid());
        assertTrue(new HostGraphicsPort.SamplerImageHandles(1L, 2L).isValid());

        assertFalse(HostGraphicsPort.HostResolveTargetDesc.EMPTY.isValid());
        var validTarget = new HostGraphicsPort.HostResolveTargetDesc(10L, 11L, 12L, 13L, 1920, 1080, true, false);
        assertTrue(validTarget.isValid());
        assertThrows(IllegalArgumentException.class,
                () -> new HostGraphicsPort.HostResolveTargetDesc(1L, 2L, 3L, 4L, -1, 1080, true, true));

        float[] m1 = new float[16];
        float[] m2 = new float[16];
        float[] m3 = new float[16];
        m1[0] = 1.0f;
        m2[5] = 2.0f;
        m3[10] = 3.0f;
        var snap = new HostGraphicsPort.CameraMatricesSnapshot(m1, m2, m3, 1.5, 64.0, -3.25);
        m1[0] = 99.0f;
        assertEquals(1.0f, snap.viewProjColumnMajor16()[0], "Snapshot must defensively clone input arrays");
        assertArrayEquals(m2, snap.camRelViewProjColumnMajor16());
        assertArrayEquals(m3, snap.hudProjectionColumnMajor16());
        assertThrows(IllegalArgumentException.class,
                () -> new HostGraphicsPort.CameraMatricesSnapshot(new float[15], m2, m3, 0, 0, 0));
    }

    @Test
    void hostClientPortValidViewportAndForwardCompatibleDefaults() {
        HostClientPort iconified = new HostClientPort() {
            @Override public int viewportWidth() { return 0; }
            @Override public int viewportHeight() { return 0; }
            @Override public boolean isWindowIconified() { return true; }
        };
        assertFalse(iconified.hasValidViewport());
        assertEquals(Optional.empty(), iconified.gameDirectory());
        assertEquals(List.of(), iconified.buildDebugOverlayLines());

        Path gameDir = Path.of("run");
        HostClientPort active = new HostClientPort() {
            @Override public int viewportWidth() { return 1280; }
            @Override public int viewportHeight() { return 720; }
            @Override public boolean isWindowIconified() { return false; }
            @Override public Optional<Path> gameDirectory() { return Optional.of(gameDir); }
        };
        assertTrue(active.hasValidViewport());
        assertEquals(Optional.of(gameDir), active.gameDirectory());
    }

    @Test
    void hostWorldAndModelPortsExposeForwardCompatibleDefaults() {
        HostWorldPort world = new HostWorldPort() {
            @Override public void onSectionDirty(int sx, int sy, int sz, boolean inFrustum) { }
            @Override public void touchVisibleSection(int sx, int sy, int sz) { }
            @Override public void onChunkUnload(int cx, int cz) { }
            @Override public void onWorldSwitch() { }
            @Override public boolean isVanillaSuppressionEffective() { return true; }
            @Override public void requestAllSectionsRebuild() { }
        };
        world.onChunkLoaded(0, 0);
        assertEquals("", world.activeWorldId());
        assertEquals("", world.activeDimensionId());
        assertTrue(world.isVanillaSuppressionEffective());

        HostModelPort model = new HostModelPort() {
            @Override public boolean shouldInterceptDynamic(DynamicCategory category) {
                return category == DynamicCategory.ENTITY;
            }
            @Override public <T> T interceptDynamicCollector(DynamicCategory category, T delegate) {
                return delegate;
            }
        };
        assertEquals(4, HostModelPort.DynamicCategory.values().length);
        assertTrue(model.shouldInterceptDynamic(HostModelPort.DynamicCategory.ENTITY));
        assertFalse(model.shouldInterceptDynamic(HostModelPort.DynamicCategory.PARTICLE));
        assertEquals(0, model.materialTableVersion());
        model.onResourceReload();

        HostGraphicsPort graphics = new HostGraphicsPort() {
            @Override public boolean isVulkanBackendActive() { return true; }
            @Override public long physicalDeviceHandle() { return 1L; }
            @Override public long deviceHandle() { return 2L; }
            @Override public long currentCommandBufferHandle() { return 3L; }
            @Override public Set<String> enabledFeatures() { return Set.of("INT64_ATOMICS"); }
            @Override public boolean isBufferInt64AtomicsEnabled() { return true; }
            @Override public boolean isSharedInt64AtomicsEnabled() { return false; }
            @Override public boolean isBindlessTexturesEnabled() { return true; }
            @Override public boolean isSubgroupSizeControlEnabled() { return false; }
        };
        assertEquals(HostGraphicsPort.SamplerImageHandles.INVALID, graphics.blockAtlasHandles());
        assertEquals(HostGraphicsPort.SamplerImageHandles.INVALID, graphics.lightmapHandles());
        assertEquals(HostGraphicsPort.HostResolveTargetDesc.EMPTY, graphics.activeResolveTarget());
        graphics.close();
    }
}
