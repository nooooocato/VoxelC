package dev.voxelc.testutil;

import dev.voxelc.schema.layout.GeneralQuadLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Shared test double recording dynamic Stream 2 submissions and {@link GeneralQuadLayout.GeneralQuad}
 * emissions for headless adapter and core tests (Spec Section 6.3).
 */
public final class RecordingSubmitNodeCollector {

    /**
     * Recorded dynamic quad submission entry.
     *
     * @param category      logical category name (e.g. {@code "ENTITY"}, {@code "PARTICLE"})
     * @param textureSlot   resolved bindless texture slot
     * @param depthBiasTier depth bias tier ({@code 0..15})
     * @param quad          emitted 80-byte {@link GeneralQuadLayout.GeneralQuad}
     */
    public record Submission(
            String category,
            int textureSlot,
            int depthBiasTier,
            GeneralQuadLayout.GeneralQuad quad
    ) {
        public Submission {
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(quad, "quad");
        }
    }

    private final List<Submission> submissions = new ArrayList<>();
    private int rollbackCount;

    /**
     * Records a submitted dynamic quad.
     *
     * @param category      logical category name
     * @param textureSlot   resolved bindless texture slot
     * @param depthBiasTier depth bias tier ({@code 0..15})
     * @param quad          emitted 80B quad
     */
    public void record(
            String category,
            int textureSlot,
            int depthBiasTier,
            GeneralQuadLayout.GeneralQuad quad) {
        submissions.add(new Submission(category, textureSlot, depthBiasTier, quad));
    }

    /**
     * Records a rollback of the most recently appended quad (e.g. degenerate cross product).
     */
    public void recordRollback() {
        rollbackCount++;
        if (!submissions.isEmpty()) {
            submissions.removeLast();
        }
    }

    /**
     * Returns an immutable snapshot of all surviving recorded submissions.
     *
     * @return recorded submissions
     */
    public List<Submission> submissions() {
        return List.copyOf(submissions);
    }

    /**
     * Returns the total number of quad rollbacks triggered.
     *
     * @return rollback count
     */
    public int rollbackCount() {
        return rollbackCount;
    }

    /**
     * Clears all recorded submissions and resets the rollback counter.
     */
    public void reset() {
        submissions.clear();
        rollbackCount = 0;
    }
}
