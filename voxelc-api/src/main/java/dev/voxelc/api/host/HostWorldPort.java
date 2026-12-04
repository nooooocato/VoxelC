package dev.voxelc.api.host;

/**
 * Pure JDK 25 host world-streaming, section-residency, and vanilla terrain suppression port.
 *
 * <p>Decouples {@code voxelc-core} from loader- and Minecraft-specific chunk/level APIs and
 * includes forward-compatible hooks for {@code world_streaming_lod_v4}.
 */
public interface HostWorldPort {

    /**
     * Invoked when a world section is compiled or dirtied.
     *
     * @param sectionX  world section X coordinate
     * @param sectionY  world section Y coordinate
     * @param sectionZ  world section Z coordinate
     * @param inFrustum whether the section is currently inside the camera frustum
     */
    void onSectionDirty(int sectionX, int sectionY, int sectionZ, boolean inFrustum);

    /**
     * Marks a resident section as visible in the current frame for LRU residency tracking.
     *
     * @param sectionX world section X coordinate
     * @param sectionY world section Y coordinate
     * @param sectionZ world section Z coordinate
     */
    void touchVisibleSection(int sectionX, int sectionY, int sectionZ);

    /**
     * Invoked when a chunk column becomes loaded in the client world (forward-compatible LOD hook).
     *
     * @param chunkX chunk X coordinate
     * @param chunkZ chunk Z coordinate
     */
    default void onChunkLoaded(int chunkX, int chunkZ) {
    }

    /**
     * Invoked when a chunk column unloads from the client world.
     *
     * @param chunkX chunk X coordinate
     * @param chunkZ chunk Z coordinate
     */
    void onChunkUnload(int chunkX, int chunkZ);

    /**
     * Invoked on dimension change or world unload; advances world epoch and resets resident state.
     */
    void onWorldSwitch();

    /**
     * @return stable identifier for the active world/save (empty if no world is loaded)
     */
    default String activeWorldId() {
        return "";
    }

    /**
     * @return stable identifier for the active dimension (e.g. {@code minecraft:overworld}, or empty)
     */
    default String activeDimensionId() {
        return "";
    }

    /**
     * @return {@code true} when vanilla terrain meshing should be suppressed for VoxelC takeover
     */
    boolean isVanillaSuppressionEffective();

    /**
     * Requests a full rebuild of all loaded client sections (e.g. when suppression or resources change).
     */
    void requestAllSectionsRebuild();
}
