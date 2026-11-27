package dev.voxelc.adapter.registry;

import dev.voxelc.core.layout.GeneralQuadLayout;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Flat {@link IdentityHashMap}-backed registry dispatching Stream 2 dynamic objects to their
 * registered {@link DynamicExtractor} by exact runtime class in O(1) with zero unchecked casts.
 */
public final class DynamicExtractorRegistry {

    private record TypedEntry<T>(Class<T> type, DynamicExtractor<T> extractor) {
        void extract(Object raw, float partialTick, Consumer<GeneralQuadLayout.GeneralQuad> sink) {
            extractor.extract(type.cast(raw), partialTick, sink);
        }
    }

    private final Map<Class<?>, TypedEntry<?>> byClass = new IdentityHashMap<>();

    /**
     * Registers {@code extractor} for exact runtime class {@code type}.
     *
     * @param type      concrete class key
     * @param extractor extractor implementation
     * @param <T>       dynamic object type
     */
    public synchronized <T> void register(Class<T> type, DynamicExtractor<T> extractor) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(extractor, "extractor");
        byClass.put(type, new TypedEntry<>(type, extractor));
    }

    /** Returns whether an extractor is registered for {@code type}. */
    public boolean hasExtractor(Class<?> type) {
        return type != null && byClass.containsKey(type);
    }

    /**
     * Dispatches {@code source} to its registered extractor if present.
     *
     * @param source      dynamic object instance
     * @param partialTick frame interpolation tick
     * @param sink        target quad sink
     * @return {@code true} if an extractor matched and ran
     */
    public boolean extract(
            Object source,
            float partialTick,
            Consumer<GeneralQuadLayout.GeneralQuad> sink
    ) {
        if (source == null || sink == null) {
            return false;
        }
        TypedEntry<?> entry = byClass.get(source.getClass());
        if (entry == null) {
            return false;
        }
        entry.extract(source, partialTick, sink);
        return true;
    }

    /** @return number of registered dynamic extractors. */
    public int size() {
        return byClass.size();
    }
}
