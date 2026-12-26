package dev.voxelc.lod.harness;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Random;

/**
 * Deterministic crash/torn-tail fault injector for {@code .vclod5} segment files ({@code
 * pack_*.vclod5}). Simulates power-loss partial writes, zeroed commit magic, corrupt trailing
 * CRC32, and random garbage tails past the last committed record boundary.
 */
public final class TornTailFaultInjector {

    /** Fault class injected at the tail of a {@code pack_*.vclod5} segment file. */
    public enum TailFaultKind {
        /**
         * Truncates the final record to a random mid-record offset {@code [1 .. recordLen - 1]}.
         */
        MID_RECORD_TRUNCATION,
        /**
         * Zeroes {@code RECORD_MAGIC ("V5RC")} on the final record (crash before releaseFence
         * commit).
         */
        UNCOMMITTED_MAGIC_ZEROED,
        /** Flips bits in the 4-byte trailing CRC32 of the final record. */
        CORRUPT_TRAILER_CRC32,
        /** Appends random partial garbage bytes past the last valid committed record. */
        GARBAGE_PARTIAL_TAIL
    }

    private TornTailFaultInjector() {}

    /**
     * Injects {@code kind} into the final record {@code [lastRecordStart .. lastRecordEnd)} of
     * {@code segmentFile} using {@code rng} for offset/payload randomization.
     */
    public static void injectTailFault(
            Path segmentFile,
            long lastRecordStart,
            long lastRecordEnd,
            TailFaultKind kind,
            Random rng)
            throws IOException {
        Objects.requireNonNull(segmentFile, "segmentFile");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(rng, "rng");
        if (!Files.isRegularFile(segmentFile)) {
            throw new IllegalArgumentException("Segment file does not exist: " + segmentFile);
        }
        long recordLen = lastRecordEnd - lastRecordStart;
        if (lastRecordStart < 0L || recordLen <= 4L) {
            throw new IllegalArgumentException(
                    "Invalid record bounds [" + lastRecordStart + ", " + lastRecordEnd + ")");
        }

        switch (kind) {
            case MID_RECORD_TRUNCATION -> {
                int cutDelta = 1 + rng.nextInt((int) Math.max(1L, recordLen - 1L));
                long cutPoint = lastRecordStart + cutDelta;
                try (FileChannel ch = FileChannel.open(segmentFile, StandardOpenOption.WRITE)) {
                    ch.truncate(cutPoint);
                }
            }
            case UNCOMMITTED_MAGIC_ZEROED -> {
                try (FileChannel ch =
                        FileChannel.open(
                                segmentFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    ByteBuffer zeroMagic = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
                    ch.write(zeroMagic, lastRecordStart);
                }
            }
            case CORRUPT_TRAILER_CRC32 -> {
                try (FileChannel ch =
                        FileChannel.open(
                                segmentFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    ByteBuffer one = ByteBuffer.allocate(1);
                    ch.read(one, lastRecordEnd - 1L);
                    one.flip();
                    byte flipped = (byte) (one.get(0) ^ (1 + rng.nextInt(254)));
                    one.clear();
                    one.put(flipped).flip();
                    ch.write(one, lastRecordEnd - 1L);
                }
            }
            case GARBAGE_PARTIAL_TAIL -> {
                int extraLen = 1 + rng.nextInt(Math.max(1, (int) Math.min(256L, recordLen - 1L)));
                byte[] junk = new byte[extraLen];
                rng.nextBytes(junk);
                try (FileChannel ch =
                        FileChannel.open(
                                segmentFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    ch.truncate(lastRecordEnd);
                    ch.write(ByteBuffer.wrap(junk), lastRecordEnd);
                }
            }
        }
    }
}
