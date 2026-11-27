package dev.voxelc.adapter.port;

/**
 * Adapter port consolidating Minecraft section compilation, level extraction, and client-level
 * lifecycle Mixin hooks (Spec Section 3.7).
 *
 * <p>Extracts compiled sections into pure DTOs, manages sprite alpha extraction for
 * {@code CutoutAlphaMask} baking, controls vanilla full-block/fluid suppression without colliding
 * with Fabric Renderer API's {@code tesselateBlock} redirector, and forwards chunk unloads and
 * world switches.
 */
public interface TerrainWorldPort {

    /**
     * Invoked when a Minecraft chunk section is compiled or dirtied.
     *
     * @param sectionX  world section X
     * @param sectionY  world section Y
     * @param sectionZ  world section Z
     * @param inFrustum whether the section is currently inside the camera frustum
     */
    void onSectionDirty(int sectionX, int sectionY, int sectionZ, boolean inFrustum);

    /**
     * Marks a resident section as visible in the current frame for LRU residency tracking.
     *
     * @param sectionX world section X
     * @param sectionY world section Y
     * @param sectionZ world section Z
     */
    void touchVisibleSection(int sectionX, int sectionY, int sectionZ);

    /**
     * Invoked when a chunk column unloads from the client level.
     *
     * @param chunkX chunk X
     * @param chunkZ chunk Z
     */
    void onChunkUnload(int chunkX, int chunkZ);

    /**
     * Invoked on dimension change or world disconnect; advances {@code worldEpoch} and resets arenas.
     */
    void onWorldSwitch();

    /**
     * Returns whether vanilla full-block / fluid meshing should be suppressed for the active view mode.
     *
     * @return {@code true} when vanilla suppression is active
     */
    boolean isVanillaSuppressionEffective();

    /**
     * Requests a full rebuild of all loaded client sections (e.g. when suppression toggles).
     */
    void requestAllSectionsRebuild();
}
