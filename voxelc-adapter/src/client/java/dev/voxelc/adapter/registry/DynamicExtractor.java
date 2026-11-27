package dev.voxelc.adapter.registry;

import dev.voxelc.core.layout.GeneralQuadLayout;
import java.util.function.Consumer;

/**
 * Type-safe Stream 2 extractor flattening a dynamic world object (Entity, BlockEntity, Particle)
 * into 80-byte {@link GeneralQuadLayout.GeneralQuad} records during the Extraction phase.
 *
 * @param <T> concrete dynamic object type
 */
@FunctionalInterface
public interface DynamicExtractor<T> {

    /**
     * Extracts zero or more camera-relative Stream 2 quads for {@code source}.
     *
     * @param source      dynamic object instance
     * @param partialTick frame interpolation tick in {@code [0, 1]}
     * @param sink        destination quad consumer (typically backed by {@code DynamicQuadRingBuffer})
     */
    void extract(T source, float partialTick, Consumer<GeneralQuadLayout.GeneralQuad> sink);
}
