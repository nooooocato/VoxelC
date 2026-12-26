package dev.voxelc.lod.deco;

import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.streaming.VoxelSectionView;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.DecoArchetype;
import java.util.Arrays;

/**
 * Deterministic 1D axis chain-merger for open-sky {@code rails} and {@code redstone dust} ({@link
 * DecoArchetype#LINEAR_INFRASTRUCTURE}) emitting bounded {@code P1} proxy spans strictly on {@code
 * G1} ({@code maxSpan = 16} blocks, {@code <= 24} cards/chunk hard cap, {@code 0} on {@code
 * G2..G5}) (Track {@code L-2} {@code FR-3}).
 */
public final class LinearChainMerger {

    /** Maximum 1D merged run length in blocks ({@code 16}). */
    public static final int MAX_SPAN_BLOCKS = 16;

    /** Hard per-chunk/section ceiling on linear infrastructure {@code P1} cards at {@code G1}. */
    public static final int MAX_CARDS_PER_CHUNK = 24;

    /** Minimum sky light nibble ({@code 0..15}) required for open-sky rail/redstone emission. */
    public static final int MIN_OPEN_SKY_LIGHT = 12;

    private static final int MAX_RAW_CHAINS = 512;
    private static final int CHAIN_STRIDE = 8; // x, y, z, spanX, spanZ, sid, sky4, blk4
    private static final ThreadLocal<MergeScratch> SCRATCH =
            ThreadLocal.withInitial(MergeScratch::new);

    /** Callback receiving one capped, deterministic 1D merged rail/redstone chain. */
    @FunctionalInterface
    public interface ChainConsumer {
        void accept(
                int x,
                int y,
                int z,
                int spanXBlocks,
                int spanZBlocks,
                int stateId,
                int sky4,
                int blk4);
    }

    private static final class MergeScratch {
        final boolean[] visited = new boolean[4096];
        final int[] chains = new int[MAX_RAW_CHAINS * CHAIN_STRIDE];
        final boolean[] emitted = new boolean[MAX_RAW_CHAINS];
    }

    private LinearChainMerger() {}

    /**
     * Scans {@code snapshot} (and optional {@code haloStates}) in deterministic {@code (y, z, x)}
     * order, merges open-sky rails &amp; redstone dust along their primary horizontal axis up to
     * {@value #MAX_SPAN_BLOCKS} blocks, and emits at most {@value #MAX_CARDS_PER_CHUNK} chains
     * (prioritizing longest runs when capped).
     */
    public static int mergeOpenSkyChains(
            VoxelSectionView snapshot,
            int[] haloStates,
            BlockStateDescriptorTable desc,
            ChainConsumer consumer) {
        if (snapshot == null || desc == null || consumer == null) {
            return 0;
        }
        MergeScratch sc = SCRATCH.get();
        Arrays.fill(sc.visited, false);
        int chainCount = 0;

        for (int y = 0; y < 16 && chainCount < MAX_RAW_CHAINS; y++) {
            for (int z = 0; z < 16 && chainCount < MAX_RAW_CHAINS; z++) {
                for (int x = 0; x < 16 && chainCount < MAX_RAW_CHAINS; x++) {
                    int idx = (y << 8) | (z << 4) | x;
                    if (sc.visited[idx]) {
                        continue;
                    }
                    int sid = stateAt(snapshot, haloStates, x, y, z);
                    if (!isEligibleOpenSkyLinear(snapshot, sid, x, y, z, desc)) {
                        continue;
                    }
                    int matId = resolveMaterialId(desc, sid);
                    if (matId <= 0) {
                        continue;
                    }
                    boolean isRedstone = DecoArchetype.isLinearRedstone(desc.flags(sid));
                    int connMask = resolveConnMask(snapshot, haloStates, x, y, z, sid, desc);
                    boolean connX = (connMask & 0b1100) != 0;
                    boolean connZ = (connMask & 0b0011) != 0;

                    int lenX =
                            measureRunX(
                                    snapshot,
                                    haloStates,
                                    sc.visited,
                                    x,
                                    y,
                                    z,
                                    matId,
                                    isRedstone,
                                    desc);
                    int lenZ =
                            measureRunZ(
                                    snapshot,
                                    haloStates,
                                    sc.visited,
                                    x,
                                    y,
                                    z,
                                    matId,
                                    isRedstone,
                                    desc);
                    boolean mergeAlongX = pickAxisX(connX, connZ, lenX, lenZ);

                    int spanX = mergeAlongX ? lenX : 1;
                    int spanZ = mergeAlongX ? 1 : lenZ;
                    for (int dz = 0; dz < spanZ; dz++) {
                        for (int dx = 0; dx < spanX; dx++) {
                            sc.visited[(y << 8) | ((z + dz) << 4) | (x + dx)] = true;
                        }
                    }

                    int packedL = snapshot.packedLight(x, y, z);
                    int sky4 = (packedL >>> 4) & 0xF;
                    int blk4 = Math.max(packedL & 0xF, desc.lightEmission(sid));
                    int base = chainCount * CHAIN_STRIDE;
                    sc.chains[base] = x;
                    sc.chains[base + 1] = y;
                    sc.chains[base + 2] = z;
                    sc.chains[base + 3] = spanX;
                    sc.chains[base + 4] = spanZ;
                    sc.chains[base + 5] = sid;
                    sc.chains[base + 6] = sky4;
                    sc.chains[base + 7] = blk4;
                    chainCount++;
                }
            }
        }
        if (chainCount == 0) {
            return 0;
        }
        if (chainCount <= MAX_CARDS_PER_CHUNK) {
            for (int i = 0; i < chainCount; i++) {
                emitChain(sc.chains, i, consumer);
            }
            return chainCount;
        }
        Arrays.fill(sc.emitted, 0, chainCount, false);
        int emittedCount = 0;
        for (int pick = 0; pick < MAX_CARDS_PER_CHUNK; pick++) {
            int bestIdx = -1;
            int bestSpan = -1;
            for (int i = 0; i < chainCount; i++) {
                if (sc.emitted[i]) {
                    continue;
                }
                int b = i * CHAIN_STRIDE;
                int span = Math.max(sc.chains[b + 3], sc.chains[b + 4]);
                if (span > bestSpan) {
                    bestSpan = span;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) {
                break;
            }
            sc.emitted[bestIdx] = true;
            emitChain(sc.chains, bestIdx, consumer);
            emittedCount++;
        }
        return emittedCount;
    }

    private static void emitChain(int[] chains, int idx, ChainConsumer consumer) {
        int b = idx * CHAIN_STRIDE;
        consumer.accept(
                chains[b],
                chains[b + 1],
                chains[b + 2],
                chains[b + 3],
                chains[b + 4],
                chains[b + 5],
                chains[b + 6],
                chains[b + 7]);
    }

    private static boolean pickAxisX(boolean connX, boolean connZ, int lenX, int lenZ) {
        if (connX && !connZ) {
            return true;
        }
        if (connZ && !connX) {
            return false;
        }
        return lenX >= lenZ;
    }

    private static int measureRunX(
            VoxelSectionView snapshot,
            int[] halo,
            boolean[] visited,
            int x0,
            int y,
            int z,
            int matId,
            boolean isRedstone,
            BlockStateDescriptorTable desc) {
        int len = 1;
        while (len < MAX_SPAN_BLOCKS && x0 + len < 16) {
            int nx = x0 + len;
            if (visited[(y << 8) | (z << 4) | nx]) {
                break;
            }
            int sid = stateAt(snapshot, halo, nx, y, z);
            if (!matchesChainMember(snapshot, sid, nx, y, z, matId, isRedstone, desc)) {
                break;
            }
            len++;
        }
        return len;
    }

    private static int measureRunZ(
            VoxelSectionView snapshot,
            int[] halo,
            boolean[] visited,
            int x,
            int y,
            int z0,
            int matId,
            boolean isRedstone,
            BlockStateDescriptorTable desc) {
        int len = 1;
        while (len < MAX_SPAN_BLOCKS && z0 + len < 16) {
            int nz = z0 + len;
            if (visited[(y << 8) | (nz << 4) | x]) {
                break;
            }
            int sid = stateAt(snapshot, halo, x, y, nz);
            if (!matchesChainMember(snapshot, sid, x, y, nz, matId, isRedstone, desc)) {
                break;
            }
            len++;
        }
        return len;
    }

    private static boolean matchesChainMember(
            VoxelSectionView snapshot,
            int sid,
            int x,
            int y,
            int z,
            int matId,
            boolean isRedstone,
            BlockStateDescriptorTable desc) {
        if (!isEligibleOpenSkyLinear(snapshot, sid, x, y, z, desc)) {
            return false;
        }
        return DecoArchetype.isLinearRedstone(desc.flags(sid)) == isRedstone
                && resolveMaterialId(desc, sid) == matId;
    }

    private static boolean isEligibleOpenSkyLinear(
            VoxelSectionView snapshot,
            int sid,
            int x,
            int y,
            int z,
            BlockStateDescriptorTable desc) {
        if (sid <= 0 || !DecoRoutingPolicy.isLinearInfrastructure(desc.flags(sid))) {
            return false;
        }
        int sky = (snapshot.packedLight(x, y, z) >>> 4) & 0xF;
        return sky >= MIN_OPEN_SKY_LIGHT;
    }

    private static int resolveMaterialId(BlockStateDescriptorTable desc, int sid) {
        int top = desc.lodProxyMaterialId(sid);
        return top > 0 ? top : desc.sideProxyMaterialId(sid);
    }

    private static int resolveConnMask(
            VoxelSectionView snapshot,
            int[] halo,
            int x,
            int y,
            int z,
            int sid,
            BlockStateDescriptorTable desc) {
        if (desc.hasBakedConnectionMask(sid)) {
            return desc.connectionMask(sid);
        }
        int mask = 0;
        if (isLinearNeighbor(snapshot, halo, x, y, z - 1, desc)) mask |= 1 << 0;
        if (isLinearNeighbor(snapshot, halo, x, y, z + 1, desc)) mask |= 1 << 1;
        if (isLinearNeighbor(snapshot, halo, x + 1, y, z, desc)) mask |= 1 << 2;
        if (isLinearNeighbor(snapshot, halo, x - 1, y, z, desc)) mask |= 1 << 3;
        return mask;
    }

    private static boolean isLinearNeighbor(
            VoxelSectionView snapshot,
            int[] halo,
            int x,
            int y,
            int z,
            BlockStateDescriptorTable desc) {
        if (x < -1 || x > 16 || y < -1 || y > 16 || z < -1 || z > 16) {
            return false;
        }
        int sid = stateAt(snapshot, halo, x, y, z);
        return sid > 0 && DecoRoutingPolicy.isLinearInfrastructure(desc.flags(sid));
    }

    private static int stateAt(VoxelSectionView snapshot, int[] halo, int x, int y, int z) {
        if (halo != null) {
            return halo[
                    (y + 1) * VoxelSectionSnapshot.HALO_SLICE
                            + (z + 1) * VoxelSectionSnapshot.HALO_DIM
                            + (x + 1)];
        }
        return snapshot.blockStateId(x, y, z);
    }
}
