package dev.voxelc.debug.core.offline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HTTP contract tests for {@link StandaloneInspectorServer} serving Web Inspector static assets and
 * {@code /api/offline/*} routes without any Minecraft or Vulkan process.
 */
final class StandaloneInspectorServerTest {

    @Test
    void servesOfflineRoutesStaticAssetsAndEnforcesOriginSecurity(@TempDir Path tempDir)
            throws Exception {
        Path cacheDir = tempDir.resolve("pyramid_v5");
        Files.createDirectories(cacheDir);
        writeSamplePack(cacheDir.resolve("pack_0000.vclod5"));

        Path assetsDir = StandaloneInspectorServer.resolveDefaultAssetDir();
        try (StandaloneInspectorServer server =
                new StandaloneInspectorServer(0, cacheDir, assetsDir)) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.boundPort();

            HttpResponse<String> status =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/automation/status"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode());
            JsonObject statusObj = JsonParser.parseString(status.body()).getAsJsonObject();
            assertTrue(statusObj.get("standaloneOffline").getAsBoolean());

            HttpResponse<String> html =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, html.statusCode());
            assertTrue(html.body().contains("VoxelC Web Inspector"));

            HttpResponse<String> summary =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/offline/summary"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, summary.statusCode());
            assertEquals(
                    1,
                    JsonParser.parseString(summary.body())
                            .getAsJsonObject()
                            .get("livePageCount")
                            .getAsInt());

            HttpResponse<String> audit =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/offline/audit"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, audit.statusCode());
            assertTrue(
                    JsonParser.parseString(audit.body())
                            .getAsJsonObject()
                            .get("ok")
                            .getAsBoolean());

            HttpResponse<String> map =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/offline/map"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, map.statusCode());
            assertTrue(JsonParser.parseString(map.body()).getAsJsonObject().has("columns"));

            HttpResponse<String> deltaHist =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(base + "/api/offline/delta-histogram"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, deltaHist.statusCode());
            JsonObject histObj = JsonParser.parseString(deltaHist.body()).getAsJsonObject();
            assertTrue(histObj.get("ok").getAsBoolean());
            assertTrue(histObj.has("l3GoNoGo"));

            HttpResponse<String> csrfBlocked =
                    client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/offline/summary"))
                                    .header("Origin", "http://evil.example:9999")
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(403, csrfBlocked.statusCode());
        }
    }

    private static void writeSamplePack(Path packFile) throws Exception {
        long nk = PackedNodeKey.pack(0, 0, 0, 3);
        int w0 = QuadData.packWord0Raw(0, 7, 0, 16, 16, QuadDirection.UP.dir(), 0, false);
        int w1 = QuadData.packWord1Raw(1, false, false, 0, 0);
        VclodV5Codec.PageNodeEntry node =
                new VclodV5Codec.PageNodeEntry(
                        nk,
                        (byte) 1,
                        (byte) 0xFF,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 48,
                        (short) 63,
                        new int[] {w0, w1},
                        new int[0],
                        new int[] {0, 0xFF4F8F32},
                        new byte[0],
                        false,
                        2,
                        6);
        VclodCodec.ReusableByteBuffer raw = new VclodCodec.ReusableByteBuffer(4096);
        int rawLen = VclodV5Codec.encodeRawPage(List.of(node), VclodCodec.IDENTITY_KEY_LOOKUP, raw);
        int crc =
                VclodV5Codec.computeCrc32(
                        ByteBuffer.wrap(raw.array(), 0, rawLen).order(ByteOrder.LITTLE_ENDIAN),
                        0,
                        rawLen);
        byte[] comp =
                LZ4Factory.fastestInstance().fastCompressor().compress(raw.array(), 0, rawLen);
        int totalBytes = (int) VclodV5SegmentFormat.totalRecordBytes(comp.length);
        ByteBuffer out = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5SegmentFormat.writeRecordPrefix(
                out, 0, VclodV5Codec.packPageKey(1, 0, 0), comp.length);
        VclodV5Codec.writeHeader(
                out,
                VclodV5SegmentFormat.RECORD_PREFIX_BYTES,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                1L,
                1,
                rawLen,
                crc);
        out.position(VclodV5SegmentFormat.RECORD_HEADER_TOTAL_BYTES);
        out.put(comp);
        int trailerCrc = VclodV5SegmentFormat.computeRecordTrailerCrc32(out, 0, comp.length);
        VclodV5SegmentFormat.writeRecordTrailerCrc32(out, 0, comp.length, trailerCrc);
        Files.write(packFile, out.array());
    }
}
