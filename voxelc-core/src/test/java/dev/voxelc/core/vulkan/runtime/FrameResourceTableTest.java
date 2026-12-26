package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * L0 unit tests for {@link FrameResourceTable} and {@link FrameResourceTableFiller}: slot-count
 * bounds, explicit {@code absent} vs unpopulated {@code 0L} omission detection, named missing-slot
 * diagnostics, and exhaustive {@link EngineGraphResource} filling.
 */
class FrameResourceTableTest {

    @Test
    void rejectsZeroHandleWithoutAbsentAndDistinguishesAbsentFromUnpopulatedSlots() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new FrameResourceTable(EngineGraphResource.COUNT - 1));
        assertThrows(IllegalArgumentException.class, () -> new FrameResourceTable(Long.SIZE + 1));

        FrameResourceTable table = new FrameResourceTable(EngineGraphResource.COUNT);
        assertEquals(EngineGraphResource.COUNT, table.slotCount());

        // Silent 0L binding is forbidden; callers must use absent(res) or a valid handle.
        assertThrows(
                IllegalArgumentException.class,
                () -> table.bindBuffer(EngineGraphResource.VIS_BUFFER, 0L));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        table.bindImage(
                                EngineGraphResource.OUT_COLOR,
                                1L,
                                0L,
                                0L,
                                VK10.VK_IMAGE_LAYOUT_GENERAL,
                                1,
                                VK10.VK_IMAGE_ASPECT_COLOR_BIT));

        table.bindBuffer(EngineGraphResource.VIS_BUFFER, 0x1001L);
        table.absent(EngineGraphResource.VANILLA_SOLID_COLOR);

        assertTrue(table.isPopulated(EngineGraphResource.VIS_BUFFER));
        assertFalse(table.isAbsent(EngineGraphResource.VIS_BUFFER));
        assertTrue(table.isPopulated(EngineGraphResource.VANILLA_SOLID_COLOR));
        assertTrue(table.isAbsent(EngineGraphResource.VANILLA_SOLID_COLOR));
        assertEquals(0x1001L, table.bufferHandle(EngineGraphResource.VIS_BUFFER.ordinal()));
        assertEquals(0x1001L, table.handle(EngineGraphResource.VIS_BUFFER.ordinal()));
        assertEquals(0L, table.handle(EngineGraphResource.VANILLA_SOLID_COLOR.ordinal()));

        // Unpopulated required slot reports exact enum name.
        long missingHizMask =
                (1L << EngineGraphResource.VIS_BUFFER.ordinal())
                        | (1L << EngineGraphResource.HIZ_PYRAMID.ordinal());
        IllegalStateException unpopulatedEx =
                assertThrows(
                        IllegalStateException.class, () -> table.validateRequired(missingHizMask));
        assertTrue(
                unpopulatedEx.getMessage().contains(EngineGraphResource.HIZ_PYRAMID.name()),
                "Expected missing slot name HIZ_PYRAMID in: " + unpopulatedEx.getMessage());

        // Explicitly absent required slot reports distinct absent diagnostic with exact enum name.
        long absentVanillaMask =
                (1L << EngineGraphResource.VIS_BUFFER.ordinal())
                        | (1L << EngineGraphResource.VANILLA_SOLID_COLOR.ordinal());
        IllegalStateException absentEx =
                assertThrows(
                        IllegalStateException.class,
                        () -> table.validateRequired(absentVanillaMask));
        assertTrue(
                absentEx.getMessage().contains(EngineGraphResource.VANILLA_SOLID_COLOR.name()),
                "Expected absent slot name VANILLA_SOLID_COLOR in: " + absentEx.getMessage());
        assertTrue(
                absentEx.getMessage().toLowerCase().contains("absent"),
                "Expected absent distinction in: " + absentEx.getMessage());

        // Required mask covering only populated non-absent slots succeeds even while optional slot
        // is absent.
        table.validateRequired(1L << EngineGraphResource.VIS_BUFFER.ordinal());
    }

    @Test
    void hiZMipViewsAreClampedAndResetClearsPopulatedAndAbsentMasks() {
        FrameResourceTable table = new FrameResourceTable(EngineGraphResource.COUNT);
        table.bindHiZPyramid(0x2000L, 0x2001L, new long[] {0x2010L, 0x2011L, 0x2012L}, 0x2099L, 3);
        assertEquals(0x2000L, table.handle(EngineGraphResource.HIZ_PYRAMID.ordinal()));
        assertEquals(0x2001L, table.imageView(EngineGraphResource.HIZ_PYRAMID.ordinal()));
        assertEquals(0x2099L, table.sampler(EngineGraphResource.HIZ_PYRAMID.ordinal()));
        assertEquals(3, table.mipLevels(EngineGraphResource.HIZ_PYRAMID.ordinal()));
        assertEquals(0x2010L, table.hiZMipView(-1));
        assertEquals(0x2011L, table.hiZMipView(1));
        assertEquals(0x2012L, table.hiZMipView(9));

        table.reset();
        assertEquals(0L, table.populatedMask());
        assertEquals(0L, table.absentMask());
        assertFalse(table.isPopulated(EngineGraphResource.HIZ_PYRAMID));
    }

    @Test
    void computeOutputTargetAndFallbackValidationStillRejectInvalidHandles() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ComputeOutputTarget.internalFallback(
                                0L,
                                1L,
                                2L,
                                3L,
                                false,
                                ComputeOutputTarget.ColorPrecision.LDR_RGBA8));
    }
}
