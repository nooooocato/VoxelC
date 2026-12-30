package dev.voxelc.debug.core.offline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-lock contract tests for RF-19 ({@code [R18-B2]} &amp; {@code [R18-B4]}):
 *
 * <ul>
 *   <li>{@link VclodPackReader} must account for the 4-byte trailing CRC32 on Epoch-13 records
 *       ({@code geometryEpoch >= TRAILER_CRC_MIN_GEOMETRY_EPOCH}) so following Epoch-14 records
 *       inside the same {@code .vclod5} segment are never silently truncated.
 *   <li>{@code ProbeCommand.waitForPendingZero} must wait until {@code vclodCoarsenBlockingPages}
 *       reaches {@code 0} without stalling on passive warm {@code vclodDirtyRegions} or older
 *       status payloads omitting {@code vclodCoarsenBlockingPages}.
 * </ul>
 */
@Tag("fast")
final class Epoch13TrailerCrcAndCoarsenWaitContractTest {

    private static final long OPTICAL_POLICY_HASH = 1L;
    private static final int EPOCH_13 = 13;
    private static final int NODE_HEADER_BYTES = 24;

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Method waitForPendingZeroMethod;

    @BeforeAll
    static void compileTools() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertNotNull(repoRoot, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK javac compiler must be available");

        ByteArrayOutputStream diagOut = new ByteArrayOutputStream();
        int rc =
                compiler.run(
                        null,
                        null,
                        diagOut,
                        "-sourcepath",
                        repoRoot.resolve("tools").toAbsolutePath().toString(),
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/VoxelCDebugCli.java").toString(),
                        repoRoot.resolve("tools/ProbeCommand.java").toString());
        assertEquals(
                0,
                rc,
                "tools/*.java compilation failed:\n" + diagOut.toString(StandardCharsets.UTF_8));

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        Epoch13TrailerCrcAndCoarsenWaitContractTest.class.getClassLoader());
        Class<?> probeClass = Class.forName("ProbeCommand", true, toolLoader);
        waitForPendingZeroMethod =
                probeClass.getDeclaredMethod(
                        "waitForPendingZero", HttpClient.class, int.class, long.class);
        waitForPendingZeroMethod.setAccessible(true);
    }

    @AfterAll
    static void closeToolLoader() throws IOException {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void packReaderScansEpoch13RecordWithTrailerCrcWithoutTruncatingFollowingEpoch14Record(
            @TempDir Path tempDir) throws Exception {
        int[] epoch13Quads =
                new int[] {
                    QuadData.packWord0Raw(0, 15, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0)
                };
        int[] epoch14SentinelQuads =
                new int[] {
                    QuadData.packWord0Raw(0, 7, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(1, false, false, 0, 0),
                    QuadData.packWord0Raw(0, 6, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
                    QuadData.packWord1Raw(0, false, false, 0, 0)
                };

        byte[] rec1Epoch13 =
                buildFramedSingleNodeRecord(
                        EPOCH_13,
                        2,
                        0,
                        0,
                        PackedNodeKey.pack(2, 0, 0, 0),
                        (short) 0,
                        (short) 63,
                        epoch13Quads);
        byte[] rec2Epoch14 =
                buildFramedSingleNodeRecord(
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        1,
                        1,
                        0,
                        PackedNodeKey.packLod0(16, 3, 0),
                        (short) 48,
                        (short) 63,
                        epoch14SentinelQuads);

        ByteArrayOutputStream segment = new ByteArrayOutputStream();
        segment.writeBytes(rec1Epoch13);
        segment.writeBytes(rec2Epoch14);
        Files.write(tempDir.resolve("pack_0000.vclod5"), segment.toByteArray());

        VclodPackReader.PackIndex scan = VclodPackReader.readDirectory(tempDir);
        VclodOfflineAnalyzer.AuditReport audit =
                VclodOfflineAnalyzer.audit(scan, OPTICAL_POLICY_HASH);

        assertEquals(
                2,
                scan.allRecords().size(),
                "Epoch-13 record trailer CRC must advance offset cleanly so following Epoch-14"
                        + " record is not truncated");

        VclodPackReader.PageRecord first = scan.allRecords().get(0);
        assertEquals(EPOCH_13, first.geometryEpoch());
        assertTrue(first.trailerCrcValid(), "Epoch-13 record must validate trailing CRC32");
        assertEquals(rec1Epoch13.length, first.totalRecordBytes());

        VclodPackReader.PageRecord second = scan.allRecords().get(1);
        assertEquals(VclodV5Codec.CURRENT_GEOMETRY_EPOCH, second.geometryEpoch());
        assertEquals(rec1Epoch13.length, second.fileOffset());
        assertTrue(second.trailerCrcValid(), "Following Epoch-14 record must validate trailer CRC");

        assertTrue(
                audit.staleEpochCount() >= 1,
                "Audit must count stale Epoch-13 record, got: " + audit.staleEpochCount());
        assertEquals(
                2,
                audit.livePageCount(),
                "Audit must see both distinct live pages across the segment");
        assertTrue(
                audit.sentinelMaterialQuadCount() >= 1,
                "Audit must still decode and catch SENTINEL_MATERIAL_QUAD in following Epoch-14"
                        + " record, got: "
                        + audit.sentinelMaterialQuadCount());
        assertFalse(audit.passed());
    }

    @Test
    void probeWaitForPendingZeroWaitsUntilCoarsenBlockingPagesDrainsEvenWithWarmDirtyRegions()
            throws Exception {
        AtomicInteger statusPollCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/automation/status",
                exchange -> {
                    int poll = statusPollCount.incrementAndGet();
                    int blockingPages = poll <= 2 ? 2 : 0;
                    String body =
                            "{\"arenaPaused\":false,\"horizonNearPending\":false,"
                                    + "\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,"
                                    + "\"vanillaChunksCompiling\":0,\"steadyFrames\":3,"
                                    + "\"renderDistance\":8,\"vclodDirtyRegions\":3,"
                                    + "\"vclodCoarsenBlockingPages\":"
                                    + blockingPages
                                    + "}";
                    sendJson(exchange, body);
                });
        server.createContext(
                "/api/automation/await-steady",
                exchange -> sendJson(exchange, "{\"steady\":true}"));
        server.start();
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            int port = server.getAddress().getPort();
            long t0 = System.nanoTime();
            invokeWaitForPendingZero(http, port, 4_000L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertTrue(
                    statusPollCount.get() >= 3,
                    "waitForPendingZero must wait until vclodCoarsenBlockingPages reaches 0,"
                            + " got statusPollCount="
                            + statusPollCount.get());
            assertTrue(
                    elapsedMs < 3_000L,
                    "Warm passive vclodDirtyRegions=3 must not stall waitForPendingZero once"
                            + " vclodCoarsenBlockingPages=0, elapsedMs="
                            + elapsedMs);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeWaitForPendingZeroDefaultsMissingCoarsenBlockingPagesToZero() throws Exception {
        AtomicInteger statusPollCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/automation/status",
                exchange -> {
                    statusPollCount.incrementAndGet();
                    String body =
                            "{\"arenaPaused\":false,\"horizonNearPending\":false,"
                                    + "\"terrainPendingCount\":0,\"terrainPendingUploadCount\":0,"
                                    + "\"vanillaChunksCompiling\":0,\"steadyFrames\":3,"
                                    + "\"renderDistance\":8}";
                    sendJson(exchange, body);
                });
        server.createContext(
                "/api/automation/await-steady",
                exchange -> sendJson(exchange, "{\"steady\":true}"));
        server.start();
        try (HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            int port = server.getAddress().getPort();
            long t0 = System.nanoTime();
            invokeWaitForPendingZero(http, port, 3_000L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertEquals(
                    2,
                    statusPollCount.get(),
                    "Missing vclodCoarsenBlockingPages field must default to 0 and finish in 2"
                            + " status polls");
            assertTrue(
                    elapsedMs < 2_000L,
                    "Missing vclodCoarsenBlockingPages must not stall waitForPendingZero,"
                            + " elapsedMs="
                            + elapsedMs);
        } finally {
            server.stop(0);
        }
    }

    private static void invokeWaitForPendingZero(HttpClient http, int port, long timeoutMs)
            throws Exception {
        try {
            waitForPendingZeroMethod.invoke(null, http, port, timeoutMs);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    private static void sendJson(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static byte[] buildFramedSingleNodeRecord(
            int geometryEpoch,
            int lodLevel,
            int pageX,
            int pageZ,
            long nodeKey,
            short minWorldY,
            short maxWorldY,
            int[] packedVoxelQuads) {
        byte[] stoneUtf8 = "minecraft:stone".getBytes(StandardCharsets.UTF_8);
        int vqCount = packedVoxelQuads.length >>> 1;
        int matPaletteBytes = 4 + (2 + 1) + (2 + stoneUtf8.length + 1);
        int biomePaletteBytes = 4 + (2 * Integer.BYTES);
        int rawLen =
                matPaletteBytes
                        + biomePaletteBytes
                        + NODE_HEADER_BYTES
                        + (packedVoxelQuads.length * Integer.BYTES);

        ByteBuffer raw = ByteBuffer.allocate(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        raw.putInt(2);
        raw.putShort((short) 0);
        raw.put(VclodCodec.MaterialKey.SENTINEL.faceRole());
        raw.putShort((short) stoneUtf8.length);
        raw.put(stoneUtf8);
        raw.put(VclodCodec.MaterialKey.ROLE_TOP);

        raw.putInt(2);
        raw.putInt(0);
        raw.putInt(0xFF808080);

        raw.putLong(PackedNodeKey.stripTier(nodeKey));
        raw.put((byte) (lodLevel & 0x7F));
        raw.put((byte) 0xFF);
        raw.put((byte) 0xF0);
        raw.put((byte) 0);
        raw.putShort((short) 0x7FFF);
        raw.putShort(minWorldY);
        raw.putShort(maxWorldY);
        raw.putShort((short) vqCount);
        raw.putShort((short) 0);
        raw.put((byte) 0);
        raw.put((byte) 0);
        for (int word : packedVoxelQuads) {
            raw.putInt(word);
        }
        assertEquals(0, raw.remaining(), "Hand-crafted raw v5 page byte count must match layout");

        byte[] rawBytes = raw.array();
        int crc32 =
                VclodV5Codec.computeCrc32(
                        ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN), 0, rawLen);
        byte[] compBytes =
                LZ4Factory.fastestInstance().fastCompressor().compress(rawBytes, 0, rawLen);
        int totalLen = (int) VclodV5SegmentFormat.totalRecordBytes(compBytes.length);

        ByteBuffer out = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeRecordPrefix(
                out, 0, VclodV5Codec.packPageKey(lodLevel, pageX, pageZ), compBytes.length);
        VclodV5Codec.writeHeader(
                out,
                VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                geometryEpoch,
                OPTICAL_POLICY_HASH,
                1,
                rawLen,
                crc32);
        out.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        out.put(compBytes);
        int trailerCrc = VclodV5SegmentFormat.computeRecordTrailerCrc32(out, 0, compBytes.length);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(out, 0, compBytes.length, trailerCrc);
        return out.array();
    }
}
