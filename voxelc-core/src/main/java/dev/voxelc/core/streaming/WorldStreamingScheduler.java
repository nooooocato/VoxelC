package dev.voxelc.core.streaming;

import java.util.Objects;

/**
 * Authoritative event-driven world streaming scheduler backed by {@link ChunkResidencyTable} and
 * {@link VelocityPredictor} ({@code FR-4}).
 *
 * <p>Holds strictly 64-bit packed section coordinates (zero retained {@code RenderSectionRegion}
 * objects), prioritizing:
 * <ol>
 *   <li>Immediate near-camera edits ({@link ChunkResidencyTable#DIRTY_HIGH_PRIORITY} or Chebyshev
 *       distance {@code <= 2}) so player block edits settle on the exact same frame;</li>
 *   <li>During high-speed elytra flight ({@code speed > 12 blocks/s}), Coarse-Before-Fine
 *       horizon closure and forward velocity-cone look-ahead sections;</li>
 *   <li>Nearest-to-predicted-camera ordering within the same priority tier.</li>
 * </ol>
 */
public final class WorldStreamingScheduler {

    /** Speed threshold (blocks/sec) above which Coarse-Before-Fine flight scheduling engages. */
    public static final double FAST_FLIGHT_SPEED_THRESHOLD = 12.0;

    /** Near-camera Chebyshev radius (in sections) unconditionally promoted to immediate tier. */
    public static final int IMMEDIATE_EDIT_RADIUS_SECTIONS = 2;

    /** Maximum batch size supported by internal zero-allocation selection scratch arrays. */
    public static final int MAX_POLL_BATCH = 64;

    private final ChunkResidencyTable residency;
    private final VelocityPredictor velocityPredictor;

    private double camX;
    private double camY;
    private double camZ;
    private int camSecX;
    private int camSecY;
    private int camSecZ;
    private float[] lodRingRadiiBlocks = {192f, 384f, 768f, 1536f, 3072f, 6144f};

    // Zero-allocation top-K selection scratch buffers used on the main render thread.
    private final long[] bestKeys = new long[MAX_POLL_BATCH];
    private final byte[] bestLods = new byte[MAX_POLL_BATCH];
    private final int[] bestFlags = new int[MAX_POLL_BATCH];
    private final long[] bestScores = new long[MAX_POLL_BATCH];

    public WorldStreamingScheduler() {
        this(new ChunkResidencyTable(), new VelocityPredictor());
    }

    public WorldStreamingScheduler(ChunkResidencyTable residency, VelocityPredictor velocityPredictor) {
        this.residency = Objects.requireNonNull(residency, "residency");
        this.velocityPredictor = Objects.requireNonNull(velocityPredictor, "velocityPredictor");
    }

    public ChunkResidencyTable residency() {
        return residency;
    }

    public VelocityPredictor velocityPredictor() {
        return velocityPredictor;
    }

    public long worldEpoch() {
        return residency.worldEpoch();
    }

    /** Updates camera position, frame delta time, and optional Clipmap ring radii (in blocks). */
    public void updateCamera(
            double camX, double camY, double camZ, double dtSeconds, float[] clipmapRingRadiiBlocks) {
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        this.camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        this.camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        velocityPredictor.update(camX, camY, camZ, dtSeconds);
        if (clipmapRingRadiiBlocks != null && clipmapRingRadiiBlocks.length >= 6) {
            this.lodRingRadiiBlocks = clipmapRingRadiiBlocks;
        }
    }

    /** Records that chunk column {@code (chunkX, chunkZ)} loaded with sections {@code [minSecY..maxSecY]}. */
    public void onChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        residency.markChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    /** Evicts unloaded chunk column {@code (chunkX, chunkZ)} from the residency table. */
    public int onChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        return residency.markChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    /** Marks a single section dirty (geometry, light, biome, or high-priority player edit). */
    public long onSectionDirty(int sx, int sy, int sz, int dirtyFlags) {
        return residency.markSectionDirty(sx, sy, sz, dirtyFlags);
    }

    /** Marks an inclusive 3D range of sections dirty. */
    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int dirtyFlags) {
        for (int sy = minY; sy <= maxY; sy++) {
            for (int sz = minZ; sz <= maxZ; sz++) {
                for (int sx = minX; sx <= maxX; sx++) {
                    residency.markSectionDirty(sx, sy, sz, dirtyFlags);
                }
            }
        }
    }

    /** Marks a completed section upload/meshing result. */
    public boolean onSectionCompleted(long sectionKey, long epoch, long generation, byte lod, boolean empty) {
        return residency.markCompleted(sectionKey, epoch, generation, lod, empty);
    }

    /** Restores a cancelled/backpressured section to {@code DIRTY} so zero sections are ever lost. */
    public boolean onSectionCancelled(long sectionKey, long epoch, long generation, int restoredFlags) {
        return residency.markCancelled(sectionKey, epoch, generation, restoredFlags);
    }

    /** Resets residency and flight velocity predictor on world/dimension switch. */
    public long onWorldReset() {
        velocityPredictor.reset();
        return residency.resetWorld();
    }

    /**
     * Selects up to {@code maxCount} highest-priority dirty sections, transitions them to
     * {@code IN_FLIGHT}, and writes their packed keys, target LODs, dirty flags, and generations
     * into caller-provided primitive arrays with zero per-frame heap allocations.
     *
     * @return number of sections selected and transitioned to {@code IN_FLIGHT}
     */
    public int pollNextBatch(
            int maxCount,
            long[] outKeys,
            byte[] outTargetLods,
            int[] outDirtyFlags,
            long[] outGenerations
    ) {
        Objects.requireNonNull(outKeys, "outKeys");
        Objects.requireNonNull(outTargetLods, "outTargetLods");
        Objects.requireNonNull(outDirtyFlags, "outDirtyFlags");
        Objects.requireNonNull(outGenerations, "outGenerations");

        int limit = Math.min(Math.min(maxCount, MAX_POLL_BATCH),
                Math.min(Math.min(outKeys.length, outTargetLods.length),
                        Math.min(outDirtyFlags.length, outGenerations.length)));
        if (limit <= 0 || residency.dirtyCount() == 0) {
            return 0;
        }

        double speed = velocityPredictor.speedBlocksPerSec();
        boolean fastFlight = speed >= FAST_FLIGHT_SPEED_THRESHOLD;
        double predX = velocityPredictor.predictedX(camX, VelocityPredictor.DEFAULT_LOOK_AHEAD_SECONDS);
        double predY = velocityPredictor.predictedY(camY, VelocityPredictor.DEFAULT_LOOK_AHEAD_SECONDS);
        double predZ = velocityPredictor.predictedZ(camZ, VelocityPredictor.DEFAULT_LOOK_AHEAD_SECONDS);
        double dirX = velocityPredictor.dirX();
        double dirY = velocityPredictor.dirY();
        double dirZ = velocityPredictor.dirZ();

        int[] selected = {0};
        long[] worstScore = {Long.MIN_VALUE};
        int[] worstIdx = {0};

        residency.forEachDirty((key, flags, gen, residentLod) -> {
            int sx = ChunkResidencyTable.unpackX(key);
            int sy = ChunkResidencyTable.unpackY(key);
            int sz = ChunkResidencyTable.unpackZ(key);

            double centerX = (sx << 4) + 8.0;
            double centerY = (sy << 4) + 8.0;
            double centerZ = (sz << 4) + 8.0;
            double dxCam = centerX - camX;
            double dyCam = centerY - camY;
            double dzCam = centerZ - camZ;
            double dist3dBlocks = Math.sqrt(dxCam * dxCam + dyCam * dyCam + dzCam * dzCam);
            byte targetLod = selectTargetLod(dist3dBlocks);

            long score = computePriorityScore(
                    sx, sy, sz, centerX, centerY, centerZ,
                    predX, predY, predZ, dirX, dirY, dirZ,
                    fastFlight, flags, targetLod);

            int count = selected[0];
            if (count == limit && score >= worstScore[0]) {
                return;
            }
            if (count < limit) {
                bestKeys[count] = key;
                bestLods[count] = targetLod;
                bestFlags[count] = flags;
                bestScores[count] = score;
                selected[0] = count + 1;
                if (score > worstScore[0]) {
                    worstScore[0] = score;
                    worstIdx[0] = count;
                }
            } else {
                int w = worstIdx[0];
                bestKeys[w] = key;
                bestLods[w] = targetLod;
                bestFlags[w] = flags;
                bestScores[w] = score;
                long newWorst = Long.MIN_VALUE;
                int newWorstIdx = 0;
                for (int i = 0; i < limit; i++) {
                    if (bestScores[i] > newWorst) {
                        newWorst = bestScores[i];
                        newWorstIdx = i;
                    }
                }
                worstScore[0] = newWorst;
                worstIdx[0] = newWorstIdx;
            }
        });

        int count = selected[0];
        // Insertion-sort the small top-K batch ascending by score (lower = higher priority).
        for (int i = 1; i < count; i++) {
            long sk = bestScores[i];
            long kk = bestKeys[i];
            byte lk = bestLods[i];
            int fk = bestFlags[i];
            int j = i - 1;
            while (j >= 0 && bestScores[j] > sk) {
                bestScores[j + 1] = bestScores[j];
                bestKeys[j + 1] = bestKeys[j];
                bestLods[j + 1] = bestLods[j];
                bestFlags[j + 1] = bestFlags[j];
                j--;
            }
            bestScores[j + 1] = sk;
            bestKeys[j + 1] = kk;
            bestLods[j + 1] = lk;
            bestFlags[j + 1] = fk;
        }

        int emitted = 0;
        for (int i = 0; i < count; i++) {
            long gen = residency.markInFlight(bestKeys[i]);
            if (gen >= 0L) {
                outKeys[emitted] = bestKeys[i];
                outTargetLods[emitted] = bestLods[i];
                outDirtyFlags[emitted] = bestFlags[i];
                outGenerations[emitted] = gen;
                emitted++;
            }
        }
        return emitted;
    }

    /** Selects target Clipmap LOD {@code [0..5]} from 3D Euclidean camera distance in blocks. */
    public byte selectTargetLod(double dist3dBlocks) {
        for (int lod = 0; lod < 5; lod++) {
            if (dist3dBlocks <= lodRingRadiiBlocks[lod]) {
                return (byte) lod;
            }
        }
        return 5;
    }

    /**
     * Computes ascending priority score (lower score = dispatched sooner).
     * Tier 0: immediate player edits / near-camera ({@code <= 2} sections).
     * Tier 1: Coarse-Before-Fine during fast flight ({@code targetLod >= 1}, coarser first) +
     *         forward velocity-cone bonus.
     * Tier 2: Standard predicted-camera distance ordering.
     */
    private long computePriorityScore(
            int sx, int sy, int sz,
            double centerX, double centerY, double centerZ,
            double predX, double predY, double predZ,
            double dirX, double dirY, double dirZ,
            boolean fastFlight,
            int dirtyFlags,
            byte targetLod
    ) {
        int chebCam = Math.max(Math.abs(sx - camSecX), Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)));
        double dxPred = centerX - predX;
        double dyPred = centerY - predY;
        double dzPred = centerZ - predZ;
        double distPredBlocks = Math.sqrt(dxPred * dxPred + dyPred * dyPred + dzPred * dzPred);
        long distScore = Math.min(1_000_000L, (long) (distPredBlocks * 16.0));

        // Tier 0: immediate player edits & immediate near-camera sections.
        if ((dirtyFlags & ChunkResidencyTable.DIRTY_HIGH_PRIORITY) != 0
                || chebCam <= IMMEDIATE_EDIT_RADIUS_SECTIONS) {
            return distScore;
        }

        // Apply velocity-cone alignment bonus when flying.
        if (fastFlight && distPredBlocks > 1.0) {
            double cosAngle = (dxPred * dirX + dyPred * dirY + dzPred * dirZ) / distPredBlocks;
            if (cosAngle > 0.25) {
                distScore = (long) (distScore * (1.0 - 0.45 * cosAngle));
            }
            // Coarse-Before-Fine: during fast flight, coarser Clipmap tiers close the horizon ahead of distant LOD 0.
            if (targetLod > 0) {
                long coarseTier = (long) (6 - targetLod) * 2_000_000L;
                return 10_000_000L + coarseTier + distScore;
            }
            return 30_000_000L + distScore;
        }

        // Steady walk/hover: nearest-first with slight preference for LOD 0 inside near rings.
        return 10_000_000L + ((long) targetLod * 2_000_000L) + distScore;
    }
}
