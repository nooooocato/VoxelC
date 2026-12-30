package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Package-private helpers for canonical Block-ID {@link VclodCodec.MaterialKey} construction,
 * fallback resolution, and order-invariant pack-hash folding.
 */
final class BlockMaterialStableKeys {

    private static final long FNV1A_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV1A_PRIME = 0x100000001b3L;

    record CandidateRank(boolean tinted, boolean defaultState, int dir, String stateSortKey) {
        static CandidateRank of(int tintType, BlockState state, int dir) {
            boolean tinted = tintType != MaterialEntryLayout.TINT_NONE;
            boolean defaultState =
                    state != null && state.equals(state.getBlock().defaultBlockState());
            String stateSortKey = state != null ? state.toString() : "";
            return new CandidateRank(tinted, defaultState, dir, stateSortKey);
        }

        boolean outranks(CandidateRank existing) {
            if (existing == null) {
                return true;
            }
            if (this.tinted != existing.tinted) {
                return this.tinted;
            }
            if (this.defaultState != existing.defaultState) {
                return this.defaultState;
            }
            if (this.dir != existing.dir) {
                return this.dir < existing.dir;
            }
            return this.stateSortKey.compareTo(existing.stateSortKey) < 0;
        }
    }

    private BlockMaterialStableKeys() {}

    static VclodCodec.MaterialKey buildKey(
            BlockState state,
            int dir,
            String explicitSpriteKey,
            boolean hasOverlay,
            boolean pureFluid) {
        String spriteKey = explicitSpriteKey;
        if (spriteKey == null || spriteKey.isEmpty()) {
            spriteKey = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        }
        byte role;
        if (pureFluid) {
            role = VclodCodec.MaterialKey.ROLE_FLUID;
        } else if (hasOverlay) {
            role = VclodCodec.MaterialKey.ROLE_OVERLAY;
        } else if (dir == QuadDirection.UP.dir()) {
            role = VclodCodec.MaterialKey.ROLE_TOP;
        } else if (dir == QuadDirection.DOWN.dir()) {
            role = VclodCodec.MaterialKey.ROLE_BOTTOM;
        } else {
            role = VclodCodec.MaterialKey.ROLE_SIDE;
        }
        return new VclodCodec.MaterialKey(spriteKey, role);
    }

    static int resolveWithFallback(
            Map<VclodCodec.MaterialKey, Integer> idByStableKey, VclodCodec.MaterialKey key) {
        if (key == null || key.spriteKey().isEmpty()) {
            return 0;
        }
        Integer hit = idByStableKey.get(key);
        if (hit != null) {
            return hit;
        }
        byte role = key.faceRole();
        byte fallbackRole;
        if (role == VclodCodec.MaterialKey.ROLE_BOTTOM) {
            fallbackRole = VclodCodec.MaterialKey.ROLE_TOP;
        } else if (role == VclodCodec.MaterialKey.ROLE_OVERLAY) {
            fallbackRole = VclodCodec.MaterialKey.ROLE_SIDE;
        } else {
            return -1;
        }
        Integer fallback =
                idByStableKey.get(new VclodCodec.MaterialKey(key.spriteKey(), fallbackRole));
        return fallback != null ? fallback : -1;
    }

    static long computeSpriteSignature(
            List<TextureAtlasSprite> variantSprites, TextureAtlasSprite overlaySprite) {
        long h = FNV1A_OFFSET;
        boolean folded = false;
        if (variantSprites != null) {
            for (TextureAtlasSprite s : variantSprites) {
                if (s != null && s.contents() != null) {
                    h = (h ^ 0x1F) * FNV1A_PRIME;
                    h = foldString(h, s.contents().name().toString());
                    folded = true;
                }
            }
        }
        if (overlaySprite != null && overlaySprite.contents() != null) {
            h = (h ^ 0x1E) * FNV1A_PRIME;
            h = foldString(h, overlaySprite.contents().name().toString());
            folded = true;
        }
        if (!folded) {
            return 0L;
        }
        return h == 0L ? 1L : h;
    }

    static long computeResourcePackHash(
            Map<VclodCodec.MaterialKey, Integer> idByStableKey,
            Map<Integer, Long> spriteSigById,
            IntFunction<MaterialEntryLayout.MaterialEntry> entryLookup) {
        long h = FNV1A_OFFSET;
        List<VclodCodec.MaterialKey> keys = new ArrayList<>(idByStableKey.keySet());
        keys.sort(
                Comparator.comparing(VclodCodec.MaterialKey::spriteKey)
                        .thenComparingInt(VclodCodec.MaterialKey::faceRole));
        for (VclodCodec.MaterialKey mk : keys) {
            h = foldString(h, mk.spriteKey());
            h = (h ^ (mk.faceRole() & 0xFF)) * FNV1A_PRIME;
            Integer id = idByStableKey.get(mk);
            if (id != null && id > 0) {
                MaterialEntryLayout.MaterialEntry entry = entryLookup.apply(id);
                if (entry != null) {
                    h = (h ^ entry.tintType()) * FNV1A_PRIME;
                    h = (h ^ entry.flags()) * FNV1A_PRIME;
                }
                Long spriteSig = spriteSigById.get(id);
                if (spriteSig != null && spriteSig != 0L) {
                    h = (h ^ spriteSig) * FNV1A_PRIME;
                }
            }
        }
        return h == 0L ? 1L : h;
    }

    private static long foldString(long h, String value) {
        long hash = h;
        for (int i = 0; i < value.length(); i++) {
            hash = (hash ^ value.charAt(i)) * FNV1A_PRIME;
        }
        return hash;
    }
}
