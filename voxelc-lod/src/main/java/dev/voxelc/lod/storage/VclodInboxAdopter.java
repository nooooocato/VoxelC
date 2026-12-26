package dev.voxelc.lod.storage;

import dev.voxelc.lod.VclodInboxBatchCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Game-JVM IO-thread adopter for immutable {@code .vclod-inbox} batches produced by the isolated
 * child-JVM {@code .mca} baker (Track {@code U3} {@code FR-5}).
 *
 * <p>Validates CRC32 and {@code geometryEpoch} before appending each pre-encoded v5 page directly
 * into {@link VclodPyramidDiskStore}'s single-writer FFM-mapped segment, eliminating Windows {@code
 * ERROR_USER_MAPPED_FILE} and cross-process mapped-file coherence races.
 */
public final class VclodInboxAdopter {

    private static final Logger LOGGER = LoggerFactory.getLogger("voxelc");
    private static final String INBOX_SUFFIX = ".vclod-inbox";

    private VclodInboxAdopter() {}

    /** Adoption outcome counters for one IO-thread sweep. */
    public record AdoptResult(int adoptedFiles, int adoptedPages, int rejectedFiles) {
        public static final AdoptResult EMPTY = new AdoptResult(0, 0, 0);
    }

    /**
     * Adopts up to {@code maxFiles} immutable {@code .vclod-inbox} batch files from {@code
     * inboxDir} into {@code pyramidStore}, deleting each file after adoption or rejection.
     */
    public static AdoptResult adoptPendingBatches(
            Path inboxDir, VclodPyramidDiskStore pyramidStore, int maxFiles) {
        Objects.requireNonNull(pyramidStore, "pyramidStore");
        if (inboxDir == null || maxFiles <= 0 || !Files.isDirectory(inboxDir)) {
            return AdoptResult.EMPTY;
        }
        List<Path> batchFiles = new ArrayList<>();
        try (Stream<Path> stream = Files.list(inboxDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(INBOX_SUFFIX))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .limit(maxFiles)
                    .forEach(batchFiles::add);
        } catch (IOException ex) {
            LOGGER.warn(
                    "VoxelC failed to scan .vclod-inbox directory {}: {}",
                    inboxDir,
                    ex.getMessage());
            return AdoptResult.EMPTY;
        }
        if (batchFiles.isEmpty()) {
            return AdoptResult.EMPTY;
        }

        int adoptedFiles = 0;
        int adoptedPages = 0;
        int rejectedFiles = 0;
        for (Path file : batchFiles) {
            boolean shouldDelete = false;
            try {
                byte[] bytes = Files.readAllBytes(file);
                VclodInboxBatchCodec.DecodedBatch batch =
                        VclodInboxBatchCodec.decode(bytes, pyramidStore.expectedGeometryEpoch());
                int filePages = 0;
                for (VclodInboxBatchCodec.EncodedPageRecord rec : batch.pages()) {
                    if (pyramidStore.appendPreEncodedPage(
                                    new VclodPyramidDiskStore.PreEncodedPage(
                                            rec.lodLevel(),
                                            rec.pageX(),
                                            rec.pageZ(),
                                            rec.v5HeaderAndCompressedPayload(),
                                            rec.containsFine1m()))
                            > 0) {
                        filePages++;
                    }
                }
                if (batch.pages().isEmpty() || filePages > 0) {
                    adoptedPages += filePages;
                    adoptedFiles++;
                    shouldDelete = true;
                }
            } catch (IllegalArgumentException ex) {
                rejectedFiles++;
                shouldDelete = true;
                LOGGER.warn(
                        "VoxelC rejecting invalid .vclod-inbox batch {}: {}",
                        file.getFileName(),
                        ex.getMessage());
            } catch (IOException ex) {
                rejectedFiles++;
                LOGGER.warn(
                        "VoxelC deferring unreadable .vclod-inbox batch {}: {}",
                        file.getFileName(),
                        ex.getMessage());
            } finally {
                if (shouldDelete) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException _) {
                        // Best-effort cleanup of adopted/rejected inbox file.
                    }
                }
            }
        }
        return new AdoptResult(adoptedFiles, adoptedPages, rejectedFiles);
    }
}
