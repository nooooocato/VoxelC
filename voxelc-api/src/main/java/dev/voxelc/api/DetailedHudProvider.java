package dev.voxelc.api;

import java.util.List;

/** SPI provider for the detailed F7 {@code [VoxelC|*]} diagnostic HUD lines. */
public interface DetailedHudProvider {

    /** Zero-allocation no-op provider used when no {@code voxelc-agent} is attached. */
    DetailedHudProvider NO_OP =
            new DetailedHudProvider() {
                @Override
                public boolean isAvailable() {
                    return false;
                }

                @Override
                public List<String> buildDetailedLines() {
                    return List.of();
                }
            };

    /**
     * Returns whether detailed diagnostic HUD lines are available from an attached agent.
     *
     * @return {@code true} if detailed HUD data is available
     */
    boolean isAvailable();

    /**
     * Builds the tagged detailed F7 HUD lines (formatted with {@code n/a} for unmeasured metrics).
     *
     * @return immutable list of HUD lines (empty when unavailable)
     */
    List<String> buildDetailedLines();
}
