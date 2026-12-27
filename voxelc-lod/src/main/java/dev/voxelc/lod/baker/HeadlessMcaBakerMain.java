package dev.voxelc.lod.baker;

import dev.voxelc.lod.BakeDictionaryCodec;
import dev.voxelc.lod.HorizonBeaconStream2Emitter;
import dev.voxelc.lod.McaPureJdkDecoder;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.ThinShellStructureDetector;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodInboxBatchCodec;
import dev.voxelc.lod.VclodPaletteIntegrityGuard;
import dev.voxelc.lod.VclodQuadrantFraming;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.storage.BlockCompressor;
import dev.voxelc.lod.storage.BlockCompressors;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Isolated headless pure-JDK child-JVM {@code .mca} pre-baker entrypoint (Track {@code U3} {@code
 * FR-5}).
 *
 * <p>Strictly zero {@code net.minecraft.*} and zero {@code net.fabricmc.*} imports: runs directly
 * on a standalone {@code -Xmx2G -XX:+UseParallelGC} child JVM using extracted Jar-in-Jar {@code
 * voxelc-core}/{@code voxelc-api}/{@code lz4-java} artifacts, reads {@code .mca} regions read-only,
 * skips active {@code serverRd + 4} regions, writes immutable {@code .vclod-inbox} batches for
 * Game-JVM IO-thread adoption, and enforces a parent-PID watchdog + {@code 3}-thread {@link
 * Thread#MIN_PRIORITY} default (configurable, capped at {@code 4}).
 */
public final class HeadlessMcaBakerMain {

    public static final int DEFAULT_THREADS = 3;
    public static final int MAX_THREADS = 4;
    public static final int DEFAULT_MAX_RADIUS_CHUNKS = VclodV5Codec.MAX_PYRAMID_DISK_RADIUS_CHUNKS;

    private HeadlessMcaBakerMain() {}

    /** Immutable configuration for one headless or pause-fallback {@code .mca} pre-bake run. */
    public record BakeJobConfig(
            Path regionDir,
            Path dictionaryFile,
            Path inboxDir,
            Path progressFile,
            Path checkpointFile,
            Path cancelFile,
            long parentPid,
            int threads,
            int centerChunkX,
            int centerChunkZ,
            int maxRadiusChunks,
            int activeSkipRadiusChunks,
            boolean hasSkyLight,
            int geometryEpoch,
            long expectedModsetHash) {
        public BakeJobConfig {
            Objects.requireNonNull(regionDir, "regionDir");
            Objects.requireNonNull(dictionaryFile, "dictionaryFile");
            Objects.requireNonNull(inboxDir, "inboxDir");
            threads = Math.clamp(threads, 1, MAX_THREADS);
            maxRadiusChunks =
                    Math.clamp(maxRadiusChunks, 16, VclodV5Codec.MAX_PYRAMID_DISK_RADIUS_CHUNKS);
        }
    }

    /** Live progress &amp; summary snapshot emitted atomically to {@code progress.json}. */
    public record BakeProgressSnapshot(
            String state,
            int totalRegions,
            int completedRegions,
            int skippedActiveRegions,
            int skippedResumedRegions,
            int decodedChunks,
            int skippedLegacyChunks,
            int skippedCorruptChunks,
            int writtenInboxFiles) {
        public String toJson() {
            return String.format(
                    Locale.ROOT,
                    "{\"state\":\"%s\",\"totalRegions\":%d,\"completedRegions\":%d,"
                            + "\"skippedActiveRegions\":%d,\"skippedResumedRegions\":%d,"
                            + "\"decodedChunks\":%d,\"skippedLegacyChunks\":%d,"
                            + "\"skippedCorruptChunks\":%d,\"writtenInboxFiles\":%d}%n",
                    state,
                    totalRegions,
                    completedRegions,
                    skippedActiveRegions,
                    skippedResumedRegions,
                    decodedChunks,
                    skippedLegacyChunks,
                    skippedCorruptChunks,
                    writtenInboxFiles);
        }
    }

    /** Callback receiving progress updates during in-process or pause-only fallback baking. */
    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(BakeProgressSnapshot snapshot);
    }

    public static void main(String[] args) {
        if (args != null) {
            for (String a : args) {
                if ("--help".equals(a) || "-h".equals(a)) {
                    System.out.println("VoxelC Headless Pure-JDK .mca Pre-Baker");
                    System.out.println(
                            "Usage: java -Xmx2G -XX:+UseParallelGC -cp <jars> "
                                    + HeadlessMcaBakerMain.class.getName()
                                    + " --region-dir <dir> --dict <BakeDictionary.bin> --inbox-dir <dir>"
                                    + " [--progress-file <f>] [--checkpoint-file <f>] [--cancel-file <f>]"
                                    + " [--parent-pid <pid>] [--threads 1..4] [--center-cx N] [--center-cz N]"
                                    + " [--max-radius-chunks N] [--active-skip-radius N] [--has-sky true|false]");
                    return;
                }
            }
        }
        try {
            BakeJobConfig cfg = parseArgs(args);
            AtomicBoolean parentDead = new AtomicBoolean(false);
            Thread watchdog =
                    startParentPidWatchdog(cfg.parentPid(), parentDead, Thread.currentThread());
            try {
                BooleanSupplier cancelled =
                        () ->
                                parentDead.get()
                                        || (cfg.cancelFile() != null
                                                && Files.exists(cfg.cancelFile()));
                BakeProgressSnapshot finalSnap = bakeRegions(cfg, cancelled, null);
                System.out.print(finalSnap.toJson());
                if (parentDead.get()) {
                    System.exit(2);
                }
            } finally {
                if (watchdog != null) {
                    watchdog.interrupt();
                }
            }
            System.exit(0);
        } catch (Exception ex) {
            System.err.println("[VoxelC-Baker] Fatal error: " + ex.getMessage());
            System.exit(1);
        }
    }

    /**
     * Executes a multi-threaded ({@link Thread#MIN_PRIORITY}) or 1-thread pause-only fallback bake,
     * writing immutable {@code .vclod-inbox} batches and updating resume/progress files atomically.
     */
    public static BakeProgressSnapshot bakeRegions(
            BakeJobConfig cfg, BooleanSupplier externalCancelled, ProgressListener listener)
            throws IOException {
        return bakeRegions(cfg, BlockCompressors.discoverHigh(), externalCancelled, listener);
    }

    /**
     * Executes a multi-threaded ({@link Thread#MIN_PRIORITY}) or 1-thread pause-only fallback bake
     * using the supplied {@link BlockCompressor}, writing immutable {@code .vclod-inbox} batches.
     */
    public static BakeProgressSnapshot bakeRegions(
            BakeJobConfig cfg,
            BlockCompressor compressor,
            BooleanSupplier externalCancelled,
            ProgressListener listener)
            throws IOException {
        Objects.requireNonNull(cfg, "cfg");
        Objects.requireNonNull(compressor, "compressor");
        Files.createDirectories(cfg.inboxDir());
        byte[] dictBytes = Files.readAllBytes(cfg.dictionaryFile());
        Long expectedModHash = cfg.expectedModsetHash() != 0L ? cfg.expectedModsetHash() : null;
        BakeDictionaryCodec.BakedDictionary dict =
                BakeDictionaryCodec.decode(dictBytes, expectedModHash);
        VclodPaletteIntegrityGuard.requireValidBakeDictionary(dict);
        int effectiveEpoch = cfg.geometryEpoch() > 0 ? cfg.geometryEpoch() : dict.geometryEpoch();

        Set<String> alreadyBaked = loadCheckpoint(cfg.checkpointFile());
        List<RegionFileRef> candidates =
                discoverRegions(cfg.regionDir(), cfg.centerChunkX(), cfg.centerChunkZ());

        List<RegionFileRef> work = new ArrayList<>();
        int skippedActive = 0;
        int skippedResumed = 0;
        for (RegionFileRef ref : candidates) {
            int rCenterCx = (ref.regionX() << 5) + 16;
            int rCenterCz = (ref.regionZ() << 5) + 16;
            int cheb =
                    Math.max(
                            Math.abs(rCenterCx - cfg.centerChunkX()),
                            Math.abs(rCenterCz - cfg.centerChunkZ()));
            if (cheb - 16 > cfg.maxRadiusChunks()) {
                continue;
            }
            if (McaPureJdkDecoder.intersectsActiveRegionRadius(
                    ref.regionX(),
                    ref.regionZ(),
                    cfg.centerChunkX(),
                    cfg.centerChunkZ(),
                    cfg.activeSkipRadiusChunks())) {
                skippedActive++;
                continue;
            }
            if (alreadyBaked.contains(checkpointKey(effectiveEpoch, ref.regionKey()))) {
                skippedResumed++;
                continue;
            }
            work.add(ref);
        }

        int totalRegions = work.size() + skippedResumed;
        AtomicInteger completed = new AtomicInteger(skippedResumed);
        AtomicInteger decodedChunks = new AtomicInteger();
        AtomicInteger skippedLegacy = new AtomicInteger();
        AtomicInteger skippedCorrupt = new AtomicInteger();
        AtomicInteger writtenInbox = new AtomicInteger();
        AtomicLong fine1mBytesUsed = new AtomicLong();
        Object ioLock = new Object();

        BakeProgressSnapshot init =
                new BakeProgressSnapshot(
                        "RUNNING",
                        totalRegions,
                        completed.get(),
                        skippedActive,
                        skippedResumed,
                        0,
                        0,
                        0,
                        0);
        emitProgress(cfg.progressFile(), init, listener);

        int workerCount = Math.clamp(cfg.threads(), 1, MAX_THREADS);
        int finalSkippedActive = skippedActive;
        int finalSkippedResumed = skippedResumed;
        ExecutorService pool =
                Executors.newFixedThreadPool(
                        workerCount,
                        r -> {
                            Thread t = new Thread(r, "voxelc-mca-baker");
                            t.setDaemon(true);
                            t.setPriority(Thread.MIN_PRIORITY);
                            return t;
                        });

        boolean wasCancelled = false;
        try {
            List<Future<Void>> futures = new ArrayList<>(work.size());
            for (RegionFileRef ref : work) {
                Callable<Void> task =
                        () -> {
                            if (isCancelled(externalCancelled)) {
                                return null;
                            }
                            processSingleRegion(
                                    cfg,
                                    ref,
                                    dict,
                                    effectiveEpoch,
                                    compressor,
                                    ioLock,
                                    externalCancelled,
                                    listener,
                                    totalRegions,
                                    finalSkippedActive,
                                    finalSkippedResumed,
                                    completed,
                                    decodedChunks,
                                    skippedLegacy,
                                    skippedCorrupt,
                                    writtenInbox,
                                    fine1mBytesUsed);
                            return null;
                        };
                futures.add(pool.submit(task));
            }
            for (Future<Void> f : futures) {
                if (isCancelled(externalCancelled)) {
                    wasCancelled = true;
                    break;
                }
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    wasCancelled = true;
                    break;
                } catch (ExecutionException ee) {
                    skippedCorrupt.incrementAndGet();
                }
            }
            if (isCancelled(externalCancelled)) {
                wasCancelled = true;
            }
        } finally {
            pool.shutdownNow();
        }

        String finalState = wasCancelled ? "CANCELLED" : "COMPLETED";
        BakeProgressSnapshot endSnap =
                new BakeProgressSnapshot(
                        finalState,
                        totalRegions,
                        completed.get(),
                        skippedActive,
                        skippedResumed,
                        decodedChunks.get(),
                        skippedLegacy.get(),
                        skippedCorrupt.get(),
                        writtenInbox.get());
        emitProgress(cfg.progressFile(), endSnap, listener);
        return endSnap;
    }

    /**
     * Returns {@code true} iff chunk Chebyshev distance is within {@code R_bake_1m <= 48c} ({@code
     * 768 m}).
     */
    public static boolean isFine1mAllowedAtRadiusChunks(int chebChunks) {
        return chebChunks <= ThinShellStructureDetector.BAKE_FINE_1M_RADIUS_CHUNKS;
    }

    private static void processSingleRegion(
            BakeJobConfig cfg,
            RegionFileRef ref,
            BakeDictionaryCodec.BakedDictionary dict,
            int geometryEpoch,
            BlockCompressor compressor,
            Object ioLock,
            BooleanSupplier cancelled,
            ProgressListener listener,
            int totalRegions,
            int skippedActive,
            int skippedResumed,
            AtomicInteger completed,
            AtomicInteger decodedChunks,
            AtomicInteger skippedLegacy,
            AtomicInteger skippedCorrupt,
            AtomicInteger writtenInbox,
            AtomicLong fine1mBytesUsed)
            throws IOException {
        if (isCancelled(cancelled)) {
            return;
        }
        byte[] mcaBytes;
        try {
            mcaBytes = Files.readAllBytes(ref.path());
        } catch (IOException ex) {
            skippedCorrupt.incrementAndGet();
            return;
        }
        McaPureJdkDecoder.Fine1mChunkPredicate fine1mPred =
                (cx, cz) -> {
                    int cheb =
                            Math.max(
                                    Math.abs(cx - cfg.centerChunkX()),
                                    Math.abs(cz - cfg.centerChunkZ()));
                    return isFine1mAllowedAtRadiusChunks(cheb)
                            && fine1mBytesUsed.get()
                                    < ThinShellStructureDetector.MAX_FINE_1M_DISK_BYTES;
                };
        McaPureJdkDecoder.RegionBakeResult res =
                McaPureJdkDecoder.decodeRegionToLod1Pages(
                        ref.regionX(),
                        ref.regionZ(),
                        mcaBytes,
                        dict,
                        cfg.hasSkyLight(),
                        McaPureJdkDecoder.DEFAULT_MIN_DATA_VERSION,
                        fine1mPred);
        decodedChunks.addAndGet(res.stats().decodedChunks());
        skippedLegacy.addAndGet(res.stats().skippedLegacyChunks());
        skippedCorrupt.addAndGet(res.stats().skippedCorruptChunks());

        List<VclodInboxBatchCodec.EncodedPageRecord> records =
                encodePyramidPages(
                        res,
                        dict,
                        geometryEpoch,
                        compressor,
                        cfg.centerChunkX(),
                        cfg.centerChunkZ(),
                        fine1mBytesUsed);
        if (isCancelled(cancelled)) {
            return;
        }
        if (!records.isEmpty()) {
            byte[] batchBytes =
                    VclodInboxBatchCodec.encode(geometryEpoch, dict.opticalPolicyHash(), records);
            String fileName =
                    String.format(Locale.ROOT, "r.%d.%d.vclod-inbox", ref.regionX(), ref.regionZ());
            Path target = cfg.inboxDir().resolve(fileName);
            Path tmp = cfg.inboxDir().resolve(fileName + ".tmp");
            Files.write(tmp, batchBytes);
            atomicReplace(tmp, target);
            writtenInbox.incrementAndGet();
        }
        if (isCancelled(cancelled)) {
            return;
        }

        int doneNow = completed.incrementAndGet();
        synchronized (ioLock) {
            appendCheckpoint(cfg.checkpointFile(), checkpointKey(geometryEpoch, ref.regionKey()));
            BakeProgressSnapshot snap =
                    new BakeProgressSnapshot(
                            "RUNNING",
                            totalRegions,
                            doneNow,
                            skippedActive,
                            skippedResumed,
                            decodedChunks.get(),
                            skippedLegacy.get(),
                            skippedCorrupt.get(),
                            writtenInbox.get());
            emitProgress(cfg.progressFile(), snap, listener);
        }
    }

    private static List<VclodInboxBatchCodec.EncodedPageRecord> encodePyramidPages(
            McaPureJdkDecoder.RegionBakeResult res,
            BakeDictionaryCodec.BakedDictionary dict,
            int geometryEpoch,
            BlockCompressor compressor,
            int centerCx,
            int centerCz,
            AtomicLong fine1mBytesUsed) {
        List<VclodInboxBatchCodec.EncodedPageRecord> out = new ArrayList<>();
        VclodCodec.MaterialKeyLookup keyLookup = dict.toMaterialKeyLookup();
        VclodCodec.ReusableByteBuffer rawBuf = new VclodCodec.ReusableByteBuffer(65_536);

        for (Map.Entry<Long, List<VclodV5Codec.PageNodeEntry>> entry :
                res.lod1PagesByPageKey().entrySet()) {
            long pageKey = entry.getKey();
            int pageX = VclodV5Codec.unpackPageX(pageKey);
            int pageZ = VclodV5Codec.unpackPageZ(pageKey);
            int pCenterCx =
                    pageX * VclodV5Codec.PAGE_SIZE_CHUNKS + (VclodV5Codec.PAGE_SIZE_CHUNKS >>> 1);
            int pCenterCz =
                    pageZ * VclodV5Codec.PAGE_SIZE_CHUNKS + (VclodV5Codec.PAGE_SIZE_CHUNKS >>> 1);
            int cheb = Math.max(Math.abs(pCenterCx - centerCx), Math.abs(pCenterCz - centerCz));

            List<VclodV5Codec.PageNodeEntry> lod1Nodes = entry.getValue();
            if (lod1Nodes == null || lod1Nodes.isEmpty()) {
                continue;
            }
            List<VclodV5Codec.PageBeacon> rawPageBeacons = res.lod1BeaconsByPageKey().get(pageKey);
            List<VclodV5Codec.PageBeacon> pageBeacons =
                    (rawPageBeacons != null && !rawPageBeacons.isEmpty())
                            ? HorizonBeaconStream2Emitter.deduplicateAndCapBeacons(
                                    rawPageBeacons, VclodV5Codec.MAX_PAGE_BEACONS)
                            : List.of();

            // Compute & encode L2..L4 rollup FIRST while L1 nodes still carry their full
            // volumetricSidecar,
            // then strip redundant volumetricSidecar from pre-baked L1 pages (saving 20-32%
            // inbox/disk size).
            List<VclodInboxBatchCodec.EncodedPageRecord> coarsePages = new ArrayList<>(3);
            List<VclodV5Codec.PageNodeEntry> rollupNodes = lod1Nodes;
            for (int parentLod = 2; parentLod <= 4; parentLod++) {
                rollupNodes = VclodV5Codec.rollupLodLevel(rollupNodes, parentLod);
                if (rollupNodes.isEmpty()) {
                    break;
                }
                if (VclodV5Codec.isLodAllowedAtRadiusChunks(parentLod, cheb)) {
                    coarsePages.add(
                            encodeSingleV5Page(
                                    parentLod,
                                    pageX,
                                    pageZ,
                                    rollupNodes,
                                    pageBeacons,
                                    keyLookup,
                                    geometryEpoch,
                                    dict.opticalPolicyHash(),
                                    rawBuf,
                                    compressor,
                                    false));
                }
            }
            boolean stripLod1Sidecar = !coarsePages.isEmpty();

            List<VclodV5Codec.PageNodeEntry>[] byQuad =
                    VclodQuadrantFraming.splitPageNodesByQuadrant(lod1Nodes);
            for (int q = 0; q < PyramidPageRecord.QUADRANT_COUNT; q++) {
                if (byQuad[q].isEmpty()) {
                    continue;
                }
                int rx = VclodQuadrantFraming.quadrantXFromPage(pageX, q);
                int rz = VclodQuadrantFraming.quadrantZFromPage(pageZ, q);
                int qCenterCx = VclodQuadrantFraming.unitCenterChunk(1, rx);
                int qCenterCz = VclodQuadrantFraming.unitCenterChunk(1, rz);
                int qCheb =
                        Math.max(Math.abs(qCenterCx - centerCx), Math.abs(qCenterCz - centerCz));
                if (VclodV5Codec.isLodAllowedAtRadiusChunks(1, qCheb)) {
                    List<VclodV5Codec.PageNodeEntry> pageNodes = byQuad[q];
                    boolean hasFine =
                            pageNodes.stream().anyMatch(VclodV5Codec.PageNodeEntry::fine1m);
                    if (hasFine
                            && fine1mBytesUsed.get()
                                    >= ThinShellStructureDetector.MAX_FINE_1M_DISK_BYTES) {
                        List<VclodV5Codec.PageNodeEntry> downgraded =
                                new ArrayList<>(pageNodes.size());
                        for (VclodV5Codec.PageNodeEntry n : pageNodes) {
                            downgraded.add(
                                    n.fine1m() ? VclodV5Codec.foldSingleFine1mPageNodeTo2m(n) : n);
                        }
                        pageNodes = downgraded;
                        hasFine = false;
                    }
                    if (stripLod1Sidecar) {
                        pageNodes = stripVolumetricSidecars(pageNodes);
                    }
                    List<VclodV5Codec.PageBeacon> quadBeacons =
                            filterBeaconsToQuadrant(pageBeacons, rx, rz);
                    VclodInboxBatchCodec.EncodedPageRecord rec =
                            encodeSingleV5Page(
                                    1,
                                    rx,
                                    rz,
                                    pageNodes,
                                    quadBeacons,
                                    keyLookup,
                                    geometryEpoch,
                                    dict.opticalPolicyHash(),
                                    rawBuf,
                                    compressor,
                                    hasFine);
                    if (hasFine) {
                        fine1mBytesUsed.addAndGet(rec.v5HeaderAndCompressedPayload().length);
                    }
                    out.add(rec);
                }
            }
            out.addAll(coarsePages);
        }
        return out;
    }

    private static List<VclodV5Codec.PageBeacon> filterBeaconsToQuadrant(
            List<VclodV5Codec.PageBeacon> pageBeacons, int regionX, int regionZ) {
        if (pageBeacons.isEmpty()) {
            return List.of();
        }
        List<VclodV5Codec.PageBeacon> out = new ArrayList<>(pageBeacons.size());
        for (VclodV5Codec.PageBeacon b : pageBeacons) {
            if ((b.worldX() >> 7) == regionX && (b.worldZ() >> 7) == regionZ) {
                out.add(b);
            }
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    private static List<VclodV5Codec.PageNodeEntry> stripVolumetricSidecars(
            List<VclodV5Codec.PageNodeEntry> nodes) {
        List<VclodV5Codec.PageNodeEntry> stripped = new ArrayList<>(nodes.size());
        for (VclodV5Codec.PageNodeEntry n : nodes) {
            if (n.volumetricSidecar().length == 0) {
                stripped.add(n);
            } else {
                stripped.add(
                        new VclodV5Codec.PageNodeEntry(
                                n.nodeKey(),
                                n.lodLevel(),
                                n.nodeFullOpaque8(),
                                n.uniformLight(),
                                n.visibilityMask(),
                                n.minWorldY(),
                                n.maxWorldY(),
                                n.packedVoxelQuads(),
                                n.macroCards16(),
                                n.localBiomePalette(),
                                null,
                                n.fine1m(),
                                n.deltaXzU8(),
                                n.deltaYU8(),
                                n.hasDeltaFields()));
            }
        }
        return stripped;
    }

    private static VclodInboxBatchCodec.EncodedPageRecord encodeSingleV5Page(
            int lodLevel,
            int pageX,
            int pageZ,
            List<VclodV5Codec.PageNodeEntry> nodes,
            List<VclodV5Codec.PageBeacon> beacons,
            VclodCodec.MaterialKeyLookup keyLookup,
            int geometryEpoch,
            long opticalPolicyHash,
            VclodCodec.ReusableByteBuffer rawBuf,
            BlockCompressor compressor,
            boolean containsFine1m) {
        int rawLen = VclodV5Codec.encodeRawPage(nodes, beacons, keyLookup, rawBuf);
        ByteBuffer rawWrap =
                ByteBuffer.wrap(rawBuf.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN);
        int crc = VclodV5Codec.computeCrc32(rawWrap, 0, rawLen);
        int maxComp = compressor.maxCompressedLength(rawLen);
        byte[] out = new byte[VclodV5Codec.HEADER_BYTES + maxComp];
        int compLen =
                compressor.compress(
                        rawBuf.array(), 0, rawLen, out, VclodV5Codec.HEADER_BYTES, maxComp);
        byte[] exact = new byte[VclodV5Codec.HEADER_BYTES + compLen];
        VclodV5Codec.writeHeader(
                ByteBuffer.wrap(exact, 0, VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN),
                0,
                geometryEpoch,
                opticalPolicyHash,
                nodes.size(),
                rawLen,
                crc);
        System.arraycopy(out, VclodV5Codec.HEADER_BYTES, exact, VclodV5Codec.HEADER_BYTES, compLen);
        return new VclodInboxBatchCodec.EncodedPageRecord(
                lodLevel, pageX, pageZ, exact, containsFine1m);
    }

    private static Thread startParentPidWatchdog(
            long parentPid, AtomicBoolean parentDead, Thread mainThread) {
        if (parentPid <= 0L) {
            return null;
        }
        Thread watchdog =
                new Thread(
                        () -> {
                            while (!Thread.currentThread().isInterrupted()) {
                                boolean alive =
                                        ProcessHandle.of(parentPid)
                                                .map(ProcessHandle::isAlive)
                                                .orElse(false);
                                if (!alive) {
                                    parentDead.set(true);
                                    if (mainThread != null) {
                                        mainThread.interrupt();
                                    }
                                    return;
                                }
                                try {
                                    Thread.sleep(1_000L);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                        },
                        "voxelc-baker-parent-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        return watchdog;
    }

    private static List<RegionFileRef> discoverRegions(Path regionDir, int centerCx, int centerCz)
            throws IOException {
        if (!Files.isDirectory(regionDir)) {
            return List.of();
        }
        List<RegionFileRef> list = new ArrayList<>();
        try (Stream<Path> stream = Files.list(regionDir)) {
            stream.filter(Files::isRegularFile)
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        if (!name.startsWith("r.") || !name.endsWith(".mca")) {
                            return;
                        }
                        int d2 = name.indexOf('.', 2);
                        int d3 = d2 > 2 ? name.indexOf('.', d2 + 1) : -1;
                        if (d2 > 2 && d3 == name.length() - 4) {
                            try {
                                int rx = Integer.parseInt(name.substring(2, d2));
                                int rz = Integer.parseInt(name.substring(d2 + 1, d3));
                                list.add(new RegionFileRef(rx, rz, p));
                            } catch (NumberFormatException _) {
                                // Skip non-standard filenames.
                            }
                        }
                    });
        }
        list.sort(
                Comparator.comparingLong(r -> {
                    long dx = (((long) r.regionX() << 5) + 16L) - centerCx;
                    long dz = (((long) r.regionZ() << 5) + 16L) - centerCz;
                    return dx * dx + dz * dz;
                }));
        return list;
    }

    private static String checkpointKey(int geometryEpoch, String regionKey) {
        return "e" + geometryEpoch + ":" + regionKey;
    }

    private static Set<String> loadCheckpoint(Path checkpointFile) {
        Set<String> set = new HashSet<>();
        if (checkpointFile == null || !Files.isRegularFile(checkpointFile)) {
            return set;
        }
        try {
            for (String line : Files.readAllLines(checkpointFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    set.add(trimmed);
                }
            }
        } catch (IOException _) {
            // Start fresh if checkpoint is unreadable.
        }
        return set;
    }

    private static void appendCheckpoint(Path checkpointFile, String regionKey) {
        if (checkpointFile == null) {
            return;
        }
        try {
            if (checkpointFile.getParent() != null) {
                Files.createDirectories(checkpointFile.getParent());
            }
            Files.writeString(
                    checkpointFile,
                    regionKey + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException _) {
            // Best-effort resume log.
        }
    }

    private static void emitProgress(
            Path progressFile, BakeProgressSnapshot snap, ProgressListener listener) {
        if (listener != null) {
            listener.onProgress(snap);
        }
        if (progressFile == null) {
            return;
        }
        try {
            if (progressFile.getParent() != null) {
                Files.createDirectories(progressFile.getParent());
            }
            Path tmp = progressFile.resolveSibling(progressFile.getFileName() + ".tmp");
            Files.writeString(tmp, snap.toJson(), StandardCharsets.UTF_8);
            atomicReplace(tmp, progressFile);
        } catch (IOException _) {
            // Best-effort progress sidecar.
        }
    }

    private static void atomicReplace(Path tmp, Path target) throws IOException {
        try {
            Files.move(
                    tmp,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted()
                || (cancelled != null && cancelled.getAsBoolean());
    }

    private static BakeJobConfig parseArgs(String[] args) {
        Map<String, String> kv = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String k = args[i];
            if (k.startsWith("--") && i + 1 < args.length) {
                kv.put(k, args[++i]);
            }
        }
        Path regionDir = Path.of(requireArg(kv, "--region-dir"));
        Path dictFile = Path.of(requireArg(kv, "--dict"));
        Path inboxDir = Path.of(requireArg(kv, "--inbox-dir"));
        Path progressFile =
                kv.containsKey("--progress-file") ? Path.of(kv.get("--progress-file")) : null;
        Path checkpointFile =
                kv.containsKey("--checkpoint-file") ? Path.of(kv.get("--checkpoint-file")) : null;
        Path cancelFile = kv.containsKey("--cancel-file") ? Path.of(kv.get("--cancel-file")) : null;
        long parentPid = Long.parseLong(kv.getOrDefault("--parent-pid", "0"));
        int threads =
                Integer.parseInt(kv.getOrDefault("--threads", String.valueOf(DEFAULT_THREADS)));
        int centerCx = Integer.parseInt(kv.getOrDefault("--center-cx", "0"));
        int centerCz = Integer.parseInt(kv.getOrDefault("--center-cz", "0"));
        int maxRadius =
                Integer.parseInt(
                        kv.getOrDefault(
                                "--max-radius-chunks", String.valueOf(DEFAULT_MAX_RADIUS_CHUNKS)));
        int activeSkip = Integer.parseInt(kv.getOrDefault("--active-skip-radius", "-1"));
        boolean hasSky = Boolean.parseBoolean(kv.getOrDefault("--has-sky-light", "true"));
        int epoch =
                Integer.parseInt(
                        kv.getOrDefault(
                                "--geometry-epoch",
                                String.valueOf(VclodV5Codec.CURRENT_GEOMETRY_EPOCH)));
        long modHash = Long.parseLong(kv.getOrDefault("--expected-mod-hash", "0"));
        return new BakeJobConfig(
                regionDir,
                dictFile,
                inboxDir,
                progressFile,
                checkpointFile,
                cancelFile,
                parentPid,
                threads,
                centerCx,
                centerCz,
                maxRadius,
                activeSkip,
                hasSky,
                epoch,
                modHash);
    }

    private static String requireArg(Map<String, String> kv, String key) {
        String v = kv.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Missing required argument: " + key);
        }
        return v;
    }

    private record RegionFileRef(int regionX, int regionZ, Path path) {
        String regionKey() {
            return regionX + "." + regionZ;
        }
    }
}
