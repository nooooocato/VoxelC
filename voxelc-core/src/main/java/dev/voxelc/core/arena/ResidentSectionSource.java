package dev.voxelc.core.arena;

/**
 * Read-only view of resident section metadata needed for distance sorting and culling.
 */
public interface ResidentSectionSource {

    /** Returns whether {@code slot} currently holds a live resident section. */
    boolean isActive(int slot);

    /** Returns the world section X coordinate of {@code slot}. */
    int sectionX(int slot);

    /** Returns the world section Y coordinate of {@code slot}. */
    int sectionY(int slot);

    /** Returns the world section Z coordinate of {@code slot}. */
    int sectionZ(int slot);
}
