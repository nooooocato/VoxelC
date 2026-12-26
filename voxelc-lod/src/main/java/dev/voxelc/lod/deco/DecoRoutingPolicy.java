package dev.voxelc.lod.deco;

import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;

/**
 * Pure-JDK {@code D0..D7} decoration tier routing policy shared by {@code MacroCellAggregator},
 * {@code MacroStream1ProxyExtractor}, and {@code MacroSectionMesher} (Track {@code L-2} {@code
 * FR-3}).
 *
 * <p>Guarantees:
 *
 * <ul>
 *   <li>{@code crops, carpets, snow layers, moss} ({@link DecoArchetype#SURFACE_COVER}) route
 *       strictly into Stream-0 surface representation ({@code 0} Stream-1 cards, {@code 0 B} in
 *       {@code STATIC_GENERAL_QUAD});
 *   <li>{@code rails} and {@code redstone dust} ({@link DecoArchetype#LINEAR_INFRASTRUCTURE}) emit
 *       1D axis chain-merged {@code P1} cards strictly on {@code G1} ({@code <= 24/chunk}, {@code
 *       0} on {@code G2..G5});
 *   <li>{@code D3..D7} micro-decorations ({@link DecoArchetype#MICRO_ABSORB}) emit {@code 0}
 *       Stream-1 cards.
 * </ul>
 */
public final class DecoRoutingPolicy {

    /** Bitmask matching {@code MacroCellAggregator.PROXY_P0}. */
    public static final int PROXY_P0 = 1;

    /** Bitmask matching {@code MacroCellAggregator.PROXY_P1}. */
    public static final int PROXY_P1 = 1 << 1;

    /** Bitmask matching {@code MacroCellAggregator.PROXY_P2}. */
    public static final int PROXY_P2 = 1 << 2;

    /** Bitmask matching {@code MacroCellAggregator.PROXY_P3}. */
    public static final int PROXY_P3 = 1 << 3;

    private DecoRoutingPolicy() {}

    /** Returns the {@code PROXY_P0..P3} category bitmask for a block state's {@code flags64}. */
    public static int proxyCategoryBits(long flags) {
        if (BlockStateFlagBit.BEACON_EMITTER.isSet(flags)) {
            return 0;
        }
        DecoArchetype archetype = DecoArchetype.fromFlags(flags);
        return switch (archetype) {
            case SURFACE_COVER, MICRO_ABSORB -> 0;
            case LINEAR_INFRASTRUCTURE -> PROXY_P1;
            case CONNECTED_PROP ->
                    (BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                                    || BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags))
                            ? PROXY_P0
                            : PROXY_P1;
            case TALL_RIBBON, NONE -> legacyProxyCategoryBits(flags);
        };
    }

    private static int legacyProxyCategoryBits(long flags) {
        int bits = 0;
        if (BlockStateFlagBit.GLASS_SHELL.isSet(flags)
                || BlockStateFlagBit.PORTAL_EMISSIVE.isSet(flags)) {
            bits |= PROXY_P0;
        }
        if (BlockStateFlagBit.WOODEN_FENCE.isSet(flags)
                || BlockStateFlagBit.STRUCTURAL_LATTICE.isSet(flags)
                || BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)
                || (BlockStateFlagBit.PERFORATED_SOLID.isSet(flags)
                        && !BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags))) {
            bits |= PROXY_P1;
        }
        if (BlockStateFlagBit.VERTICAL_COLUMN.isSet(flags)
                || (BlockStateFlagBit.FOLIAGE_CANOPY.isSet(flags)
                        && BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags))) {
            bits |= PROXY_P2;
        }
        if (BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                && !BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)) {
            bits |= PROXY_P3;
        }
        return bits;
    }

    /** Returns {@code true} when this state is permitted to emit {@code P3} crossed flora cards. */
    public static boolean allowsP3Flora(long flags) {
        DecoArchetype archetype = DecoArchetype.fromFlags(flags);
        if (archetype == DecoArchetype.SURFACE_COVER
                || archetype == DecoArchetype.LINEAR_INFRASTRUCTURE
                || archetype == DecoArchetype.CONNECTED_PROP
                || archetype == DecoArchetype.MICRO_ABSORB) {
            return false;
        }
        return BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                && !BlockStateFlagBit.EMISSIVE_FIXTURE.isSet(flags)
                && !BlockStateFlagBit.BEACON_EMITTER.isSet(flags);
    }

    /**
     * Returns {@code true} when this state contributes optical ground-cover splatting into
     * Stream-0.
     */
    public static boolean splatsIntoStream0Surface(long flags) {
        DecoArchetype archetype = DecoArchetype.fromFlags(flags);
        if (archetype == DecoArchetype.LINEAR_INFRASTRUCTURE
                || archetype == DecoArchetype.CONNECTED_PROP) {
            return false;
        }
        if (archetype == DecoArchetype.SURFACE_COVER) {
            return !BlockStateFlagBit.FULL_OPAQUE_CUBE.isSet(flags);
        }
        return BlockStateFlagBit.SURFACE_FLORA.isSet(flags)
                || BlockStateFlagBit.THIN_OVERLAY.isSet(flags)
                || BlockStateFlagBit.MACRO_VERTICAL_RIBBON.isSet(flags);
    }

    /**
     * Returns {@code true} if {@code flags} denotes {@link DecoArchetype#LINEAR_INFRASTRUCTURE}
     * (rails / redstone).
     */
    public static boolean isLinearInfrastructure(long flags) {
        return DecoArchetype.fromFlags(flags) == DecoArchetype.LINEAR_INFRASTRUCTURE;
    }
}
