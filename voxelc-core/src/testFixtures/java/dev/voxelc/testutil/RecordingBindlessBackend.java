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

    @Override
    public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) {
        updates.add(new SlotUpdate(slot, imageViewHandle, samplerHandle));
    }

    public List<SlotUpdate> updates() {
        return List.copyOf(updates);
    }

    public void clearUpdates() {
        updates.clear();
    }
}
