package dev.voxelc.adapter.world;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Instance-scoped lookup cache for Minecraft block registry IDs and tag sets, owned by
 * {@link ResourcePackAssetContext} and cleared explicitly on resource/datapack reloads.
 */
public final class BlockStateLookupCache {

    private final ConcurrentHashMap<Block, String> blockIdCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Block, Set<String>> blockTagsCache = new ConcurrentHashMap<>();

    /** Resolves and caches the registry ID string (e.g. {@code "minecraft:stone"}) for {@code block}. */
    public String resolveBlockId(Block block) {
        if (block == null) {
            return "";
        }
        return blockIdCache.computeIfAbsent(block, b -> BuiltInRegistries.BLOCK.getKey(b).toString());
    }

    /** Resolves and caches the immutable {@code #namespace:path} tag set for {@code state}'s block. */
    public Set<String> resolveBlockTags(BlockState state) {
        if (state == null) {
            return Set.of();
        }
        return blockTagsCache.computeIfAbsent(state.getBlock(), _ -> {
            Set<String> tags = new LinkedHashSet<>();
            state.tags().forEach(t -> tags.add("#" + t.location()));
            return tags.isEmpty() ? Set.of() : Set.copyOf(tags);
        });
    }

    /** Clears all cached block IDs and block tags on resource-pack / datapack reloads. */
    public void clearCache() {
        blockIdCache.clear();
        blockTagsCache.clear();
    }

    /** Returns the number of cached block ID entries (for unit test isolation checks). */
    public int cachedBlockIdCount() {
        return blockIdCache.size();
    }
}
