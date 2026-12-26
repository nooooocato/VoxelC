package dev.voxelc.adapter.world;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Objects;
import net.minecraft.core.SectionPos;

/**
 * Explicit boundary conversion utilities between Minecraft's {@link SectionPos} ({@code 22+22+20}
 * bit packing) and VoxelC's 55-bit {@link PackedNodeKey}.
 *
 * <p>Keeps Minecraft section coordinate packing strictly distinct from {@link PackedNodeKey} so
 * existing {@code SectionPos.asLong()} call sites are never silently mutated.
 */
public final class SectionNodeKeyCodec {

    private SectionNodeKeyCodec() {}

    /**
     * Converts a Minecraft {@link SectionPos} into a {@code LOD 0} ({@code nodeShift = 0}) {@link
     * PackedNodeKey}.
     */
    public static long fromSectionPos(SectionPos pos) {
        Objects.requireNonNull(pos, "pos");
        return PackedNodeKey.packLod0(pos.x(), pos.y(), pos.z());
    }

    /**
     * Converts a Minecraft {@link SectionPos} into a {@link PackedNodeKey} at {@code nodeShift ∈
     * [0..4]}.
     */
    public static long fromSectionPos(int nodeShift, SectionPos pos) {
        Objects.requireNonNull(pos, "pos");
        return PackedNodeKey.fromSection(nodeShift, pos.x(), pos.y(), pos.z());
    }

    /**
     * Converts a packed Minecraft {@code SectionPos.asLong()} value into a {@code LOD 0} {@link
     * PackedNodeKey}.
     */
    public static long fromSectionLong(long mcSectionPosLong) {
        return PackedNodeKey.packLod0(
                SectionPos.x(mcSectionPosLong),
                SectionPos.y(mcSectionPosLong),
                SectionPos.z(mcSectionPosLong));
    }

    /**
     * Converts a {@code LOD 0} ({@code nodeShift == 0}) {@link PackedNodeKey} back into a {@link
     * SectionPos}.
     */
    public static SectionPos toLod0SectionPos(long nodeKey) {
        int shift = PackedNodeKey.nodeShift(nodeKey);
        if (shift != 0) {
            throw new IllegalArgumentException(
                    "toLod0SectionPos requires nodeShift == 0, got " + shift);
        }
        return SectionPos.of(
                PackedNodeKey.nx(nodeKey), PackedNodeKey.ny(nodeKey), PackedNodeKey.nz(nodeKey));
    }

    /**
     * Converts any {@link PackedNodeKey} into the origin {@link SectionPos} of its {@code 1 <<
     * nodeShift} span.
     */
    public static SectionPos toOriginSectionPos(long nodeKey) {
        return SectionPos.of(
                PackedNodeKey.originSectionX(nodeKey),
                PackedNodeKey.originSectionY(nodeKey),
                PackedNodeKey.originSectionZ(nodeKey));
    }
}
