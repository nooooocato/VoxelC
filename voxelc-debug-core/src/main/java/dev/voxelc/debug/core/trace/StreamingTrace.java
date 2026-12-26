package dev.voxelc.debug.core.trace;

import dev.voxelc.core.arena.VmaBufferFactory;
import java.util.List;
import java.util.Objects;

/**
 * Immutable representation of a deterministic streaming and arena workload trace ({@code .vctrace}
 * v1).
 *
 * <p>Decouples real {@code VmaRegionArena} / {@code WorldSectionResidencyTable} / {@code
 * WorldStreamingScheduler} stress testing and hillclimbing from Minecraft client cold boots,
 * enabling {@code <= 1.5s} headless replay of high-RD flights, rapid yaw sweeps, and pool pressure.
 */
public record StreamingTrace(TraceHeader header, List<TraceTick> ticks) {

    /**
     * Bit 0 of {@link TraceEvent#flags()}: section lighting is uniform (skips 5,832 B LightGrid
     * slot).
     */
    public static final int FLAG_UNIFORM_LIGHT = 1;

    /** Event kind: load chunk column {@code (x=cx, y=minSy, z=cz, argA=maxSy, argB=topSy)}. */
    public static final byte EVENT_CHUNK_LOAD = 1;

    /** Event kind: unload chunk column {@code (x=cx, y=minSy, z=cz, argA=maxSy)}. */
    public static final byte EVENT_CHUNK_UNLOAD = 2;

    /**
     * Event kind: mark section dirty {@code (x=sx, y=sy, z=sz, argA=voxelQuads, argB=generalQuads,
     * flags)}.
     */
    public static final byte EVENT_SECTION_DIRTY = 3;

    public StreamingTrace {
        Objects.requireNonNull(header, "header");
        ticks = List.copyOf(Objects.requireNonNull(ticks, "ticks"));
    }

    /**
     * Packs uniform-light bit, LOD level {@code [0..7]}, and nodeShift {@code [0..4]} into event
     * flags.
     */
    public static int packFlags(boolean uniformLight, int lodLevel, int nodeShift) {
        return (uniformLight ? FLAG_UNIFORM_LIGHT : 0)
                | ((lodLevel & 0x7) << 1)
                | ((nodeShift & 0x7) << 4);
    }

    /** Extracts whether {@code flags} marks a uniform-light section. */
    public static boolean isUniformLight(int flags) {
        return (flags & FLAG_UNIFORM_LIGHT) != 0;
    }

    /** Extracts LOD level {@code [0..7]} from {@code flags}. */
    public static int unpackLod(int flags) {
        return (flags >>> 1) & 0x7;
    }

    /** Extracts octree {@code nodeShift} {@code [0..4]} from {@code flags}. */
    public static int unpackNodeShift(int flags) {
        return (flags >>> 4) & 0x7;
    }

    /** Header capturing scenario metadata and decoupled Arena capacity configuration. */
    public record TraceHeader(
            String scenarioName,
            long seed,
            int renderDistance,
            int maxUploadsPerTick,
            int voxelQuadCapacity,
            int generalQuadCapacity,
            int maxSectionSlots,
            int maxLightGridSlots,
            int maxBiomePaletteSlots) {
        public TraceHeader {
            Objects.requireNonNull(scenarioName, "scenarioName");
            if (renderDistance < 2) {
                throw new IllegalArgumentException(
                        "renderDistance must be >= 2: " + renderDistance);
            }
            if (maxUploadsPerTick < 1) {
                throw new IllegalArgumentException(
                        "maxUploadsPerTick must be >= 1: " + maxUploadsPerTick);
            }
        }

        /** Converts header pool capacities into a {@link VmaBufferFactory.ArenaCapacityConfig}. */
        public VmaBufferFactory.ArenaCapacityConfig toArenaCapacityConfig() {
            return new VmaBufferFactory.ArenaCapacityConfig(
                    voxelQuadCapacity,
                    generalQuadCapacity,
                    maxSectionSlots,
                    maxLightGridSlots,
                    maxBiomePaletteSlots);
        }
    }

    /** Single discrete streaming event inside a {@link TraceTick}. */
    public record TraceEvent(byte kind, int x, int y, int z, int argA, int argB, int flags) {
        public static TraceEvent chunkLoad(int cx, int cz, int minSy, int maxSy, int topSy) {
            return new TraceEvent(EVENT_CHUNK_LOAD, cx, minSy, cz, maxSy, topSy, 0);
        }

        public static TraceEvent chunkUnload(int cx, int cz, int minSy, int maxSy) {
            return new TraceEvent(EVENT_CHUNK_UNLOAD, cx, minSy, cz, maxSy, 0, 0);
        }

        public static TraceEvent sectionDirty(
                int sx,
                int sy,
                int sz,
                int voxelQuads,
                int generalQuads,
                boolean uniformLight,
                int lodLevel,
                int nodeShift) {
            return new TraceEvent(
                    EVENT_SECTION_DIRTY,
                    sx,
                    sy,
                    sz,
                    voxelQuads,
                    generalQuads,
                    packFlags(uniformLight, lodLevel, nodeShift));
        }
    }

    /** Single Render-Thread frame/tick sample in the trace. */
    public record TraceTick(
            int tickIndex,
            double camX,
            double camY,
            double camZ,
            float fwdX,
            float fwdY,
            float fwdZ,
            double angularVelDegPerSec,
            double dtSeconds,
            List<TraceEvent> events) {
        public TraceTick {
            events = List.copyOf(Objects.requireNonNull(events, "events"));
        }
    }
}
