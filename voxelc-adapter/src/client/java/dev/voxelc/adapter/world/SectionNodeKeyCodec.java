package dev.voxelc.adapter.world;

import dev.voxelc.core.streaming.NodeKey;
import java.util.Objects;
import net.minecraft.core.SectionPos;

/**
 * Explicit boundary conversion utilities between Minecraft's {@link SectionPos}
 * ({@code 22+22+20} bit packing) and VoxelC's 55-bit {@link NodeKey}.
 *
 * <p>Keeps Minecraft section coordinate packing strictly distinct from {@link NodeKey}
 * so existing {@code SectionPos.asLong()} call sites are never silently mutated.
 */
public final class SectionNodeKeyCodec {

    private SectionNodeKeyCodec() {
    }

    /** Converts a Minecraft {@link SectionPos} into a {@code LOD 0} ({@code nodeShift = 0}) {@link NodeKey}. */
    public static long fromSectionPos(SectionPos pos) {
        Objects.requireNonNull(pos, "pos");
        return NodeKey.packLod0(pos.x(), pos.y(), pos.z());
    }

    /** Converts a Minecraft {@link SectionPos} into a {@link NodeKey} at {@code nodeShift ∈ [0..4]}. */
    public static long fromSectionPos(int nodeShift, SectionPos pos) {
        Objects.requireNonNull(pos, "pos");
        return NodeKey.fromSection(nodeShift, pos.x(), pos.y(), pos.z());
    }

    /** Converts a packed Minecraft {@code SectionPos.asLong()} value into a {@code LOD 0} {@link NodeKey}. */
    public static long fromSectionLong(long mcSectionPosLong) {
        return NodeKey.packLod0(
                SectionPos.x(mcSectionPosLong),
                SectionPos.y(mcSectionPosLong),
                SectionPos.z(mcSectionPosLong));
    }

    /** Converts a {@code LOD 0} ({@code nodeShift == 0}) {@link NodeKey} back into a {@link SectionPos}. */
    public static SectionPos toLod0SectionPos(long nodeKey) {
        int shift = NodeKey.nodeShift(nodeKey);
        if (shift != 0) {
            throw new IllegalArgumentException(
                    "toLod0SectionPos requires nodeShift == 0, got " + shift);
        }
        return SectionPos.of(NodeKey.nx(nodeKey), NodeKey.ny(nodeKey), NodeKey.nz(nodeKey));
    }

    /** Converts any {@link NodeKey} into the origin {@link SectionPos} of its {@code 1 << nodeShift} span. */
    public static SectionPos toOriginSectionPos(long nodeKey) {
        return SectionPos.of(
                NodeKey.originSectionX(nodeKey),
                NodeKey.originSectionY(nodeKey),
                NodeKey.originSectionZ(nodeKey));
    }
}
