package dev.voxelc.debug.core.trace;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Compact GZIP-compressed binary codec for {@code .vctrace} v1 files (magic {@code "VCTR"}). */
public final class StreamingTraceCodec {

    private static final int MAGIC = 0x5643_5452; // "VCTR"
    private static final int FORMAT_VERSION = 1;

    private StreamingTraceCodec() {}

    /** Serializes {@code trace} to {@code path} using GZIP-compressed binary encoding. */
    public static void write(Path path, StreamingTrace trace) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(trace, "trace");
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.getParent() != null) {
            Files.createDirectories(normalized.getParent());
        }
        try (DataOutputStream out =
                new DataOutputStream(
                        new BufferedOutputStream(
                                new GZIPOutputStream(Files.newOutputStream(normalized))))) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            writeHeader(out, trace.header());
            List<StreamingTrace.TraceTick> ticks = trace.ticks();
            out.writeInt(ticks.size());
            for (StreamingTrace.TraceTick tick : ticks) {
                writeTick(out, tick);
            }
        }
    }

    /** Deserializes a {@code .vctrace} v1 file from {@code path}. */
    public static StreamingTrace read(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        try (DataInputStream in =
                new DataInputStream(
                        new BufferedInputStream(new GZIPInputStream(Files.newInputStream(path))))) {
            int magic = in.readInt();
            if (magic != MAGIC) {
                throw new IOException("Invalid .vctrace magic: 0x" + Integer.toHexString(magic));
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported .vctrace version: " + version);
            }
            StreamingTrace.TraceHeader header = readHeader(in);
            int tickCount = in.readInt();
            if (tickCount < 0 || tickCount > 1_000_000) {
                throw new IOException("Invalid tickCount in .vctrace: " + tickCount);
            }
            List<StreamingTrace.TraceTick> ticks = new ArrayList<>(tickCount);
            for (int i = 0; i < tickCount; i++) {
                ticks.add(readTick(in));
            }
            return new StreamingTrace(header, ticks);
        }
    }

    private static void writeHeader(DataOutputStream out, StreamingTrace.TraceHeader h)
            throws IOException {
        out.writeUTF(h.scenarioName());
        out.writeLong(h.seed());
        out.writeInt(h.renderDistance());
        out.writeInt(h.maxUploadsPerTick());
        out.writeInt(h.voxelQuadCapacity());
        out.writeInt(h.generalQuadCapacity());
        out.writeInt(h.maxSectionSlots());
        out.writeInt(h.maxLightGridSlots());
        out.writeInt(h.maxBiomePaletteSlots());
    }

    private static StreamingTrace.TraceHeader readHeader(DataInputStream in) throws IOException {
        return new StreamingTrace.TraceHeader(
                in.readUTF(),
                in.readLong(),
                in.readInt(),
                in.readInt(),
                in.readInt(),
                in.readInt(),
                in.readInt(),
                in.readInt(),
                in.readInt());
    }

    private static void writeTick(DataOutputStream out, StreamingTrace.TraceTick t)
            throws IOException {
        out.writeInt(t.tickIndex());
        out.writeDouble(t.camX());
        out.writeDouble(t.camY());
        out.writeDouble(t.camZ());
        out.writeFloat(t.fwdX());
        out.writeFloat(t.fwdY());
        out.writeFloat(t.fwdZ());
        out.writeDouble(t.angularVelDegPerSec());
        out.writeDouble(t.dtSeconds());
        List<StreamingTrace.TraceEvent> events = t.events();
        out.writeInt(events.size());
        for (StreamingTrace.TraceEvent e : events) {
            out.writeByte(e.kind());
            out.writeInt(e.x());
            out.writeInt(e.y());
            out.writeInt(e.z());
            out.writeInt(e.argA());
            out.writeInt(e.argB());
            out.writeInt(e.flags());
        }
    }

    private static StreamingTrace.TraceTick readTick(DataInputStream in) throws IOException {
        int tickIdx = in.readInt();
        double camX = in.readDouble();
        double camY = in.readDouble();
        double camZ = in.readDouble();
        float fwdX = in.readFloat();
        float fwdY = in.readFloat();
        float fwdZ = in.readFloat();
        double angVel = in.readDouble();
        double dt = in.readDouble();
        int evCount = in.readInt();
        if (evCount < 0 || evCount > 250_000) {
            throw new IOException(
                    "Invalid event count in .vctrace tick " + tickIdx + ": " + evCount);
        }
        List<StreamingTrace.TraceEvent> events = new ArrayList<>(evCount);
        for (int i = 0; i < evCount; i++) {
            events.add(
                    new StreamingTrace.TraceEvent(
                            in.readByte(),
                            in.readInt(),
                            in.readInt(),
                            in.readInt(),
                            in.readInt(),
                            in.readInt(),
                            in.readInt()));
        }
        return new StreamingTrace.TraceTick(
                tickIdx, camX, camY, camZ, fwdX, fwdY, fwdZ, angVel, dt, events);
    }
}
