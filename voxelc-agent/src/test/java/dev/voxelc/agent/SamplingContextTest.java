package dev.voxelc.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SamplingContextTest {

    @Test
    void propagatesImmutableContextViaScopedValueWithoutLeaking() throws Exception {
        assertFalse(SamplingContext.CURRENT.isBound());
        assertEquals(SamplingContext.UNBOUND, SamplingContext.currentOrDefault());

        SamplingContext outer =
                new SamplingContext(
                        10L, "GEOMETRY_SETUP_BIN", SamplingContext.ThreadRole.RENDER_THREAD);
        SamplingContext inner =
                new SamplingContext(10L, "MESHER", SamplingContext.ThreadRole.MESHER_WORKER);

        AtomicReference<SamplingContext> seenOuter = new AtomicReference<>();
        AtomicReference<SamplingContext> seenInner = new AtomicReference<>();
        AtomicReference<SamplingContext> seenAfterInner = new AtomicReference<>();

        String result =
                SamplingContext.callWith(
                        outer,
                        () -> {
                            assertTrue(SamplingContext.CURRENT.isBound());
                            seenOuter.set(SamplingContext.currentOrDefault());
                            SamplingContext.runWith(
                                    inner, () -> seenInner.set(SamplingContext.currentOrDefault()));
                            seenAfterInner.set(SamplingContext.currentOrDefault());
                            return "ok";
                        });

        assertEquals("ok", result);
        assertEquals(outer, seenOuter.get());
        assertEquals(inner, seenInner.get());
        assertEquals(outer, seenAfterInner.get());
        assertFalse(SamplingContext.CURRENT.isBound());
        assertEquals(SamplingContext.UNBOUND, SamplingContext.currentOrDefault());
    }
}
