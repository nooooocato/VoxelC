package dev.voxelc.testutil;

import dev.voxelc.core.material.BindlessTextureRegistry;

import java.util.ArrayList;
import java.util.List;

/**
 * Recording {@link BindlessTextureRegistry.BindlessBackend} test double.
 */
public final class RecordingBindlessBackend implements BindlessTextureRegistry.BindlessBackend {

    /** Recorded descriptor slot update. */
    public record SlotUpdate(int slot, long imageViewHandle, long samplerHandle) {
    }

    private final List<SlotUpdate> updates = new ArrayList<>();
    private final List<SlotUpdate> colorPoolUpdates = new ArrayList<>();
    private final List<SlotUpdate> alphaPoolUpdates = new ArrayList<>();

    @Override
    public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) {
        updates.add(new SlotUpdate(slot, imageViewHandle, samplerHandle));
    }

    @Override
    public void updateColorArrayPool(int poolId, long imageViewHandle, long samplerHandle) {
        colorPoolUpdates.add(new SlotUpdate(poolId, imageViewHandle, samplerHandle));
    }

    @Override
    public void updateAlphaArrayPool(int poolId, long imageViewHandle, long samplerHandle) {
        alphaPoolUpdates.add(new SlotUpdate(poolId, imageViewHandle, samplerHandle));
    }

    public List<SlotUpdate> updates() {
        return List.copyOf(updates);
    }

    public List<SlotUpdate> colorPoolUpdates() {
        return List.copyOf(colorPoolUpdates);
    }

    public List<SlotUpdate> alphaPoolUpdates() {
        return List.copyOf(alphaPoolUpdates);
    }

    public void clearUpdates() {
        updates.clear();
        colorPoolUpdates.clear();
        alphaPoolUpdates.clear();
    }
}
