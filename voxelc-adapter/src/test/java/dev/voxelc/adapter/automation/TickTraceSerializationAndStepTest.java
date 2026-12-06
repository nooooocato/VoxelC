package dev.voxelc.adapter.automation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TickTraceSerializationAndStepTest {

    @Test
    void recordsJsonlWithHeaderAndReplaysWithPreRollbackAndFrameStepping(@TempDir Path gameDir) throws Exception {
        TickTraceRecorder recorder = new TickTraceRecorder(gameDir);
        assertFalse(recorder.isRecording());

        PoseLockState.PoseSpec startPose = PoseLockState.PoseSpec.simple(0.5, 64.0, 0.5, 0.0f, 0.0f);
        recorder.startRecording("fly_past_occluder", startPose, "voxelc_autotest");
        assertTrue(recorder.isRecording());

        recorder.recordTick(0.5, 64.0, 0.5, 0.0f, 0.0f, "minecraft:torch", List.of("place:1,64,1=minecraft:stone"));
        recorder.recordTick(1.5, 64.0, 0.5, 10.0f, -2.0f, "minecraft:torch", List.of());
        recorder.recordTick(2.5, 64.0, 0.5, 20.0f, -4.0f, "minecraft:diamond_sword", List.of());
        recorder.recordTick(3.5, 64.0, 0.5, 30.0f, -6.0f, "minecraft:diamond_sword", List.of());

        Path traceFile = recorder.stopRecording();
        assertFalse(recorder.isRecording());
        assertTrue(Files.isRegularFile(traceFile));
        assertEquals(5, Files.readAllLines(traceFile).size(), "Expected 1 header line + 4 tick lines in JSONL");

        // Load and verify round-trip
        TickTraceRecorder.TraceRecording loaded = TickTraceRecorder.loadTrace(traceFile);
        assertEquals("fly_past_occluder", loaded.header().traceName());
        assertEquals("voxelc_autotest", loaded.header().worldName());
        assertEquals(4, loaded.frames().size());
        assertEquals(List.of("place:1,64,1=minecraft:stone"), loaded.frames().get(0).worldEvents());
        assertEquals("minecraft:diamond_sword", loaded.frames().get(2).heldItem());

        // Stepped replay: MUST rollback pre-existing world state first, then execute strictly N frames per stepFrames(N)
        AtomicInteger rollbackCalls = new AtomicInteger();
        List<String> appliedFrames = new ArrayList<>();
        TickTracePlayer.PlaybackSink sink = new TickTracePlayer.PlaybackSink() {
            @Override
            public void rollbackBeforeReplay() {
                rollbackCalls.incrementAndGet();
            }

            @Override
            public void applyTickFrame(TickTraceRecorder.TickFrame frame) {
                appliedFrames.add(frame.tickIndex() + "@" + frame.x() + "|" + frame.heldItem());
            }
        };

        TickTracePlayer player = new TickTracePlayer(sink);
        player.startStepped(loaded);
        assertEquals(1, rollbackCalls.get(), "Replay start must trigger pre-replay full-state rollback");
        assertEquals(TickTracePlayer.Mode.PAUSED, player.mode());

        // Tick while paused -> must NOT advance
        player.onClientTick();
        assertTrue(appliedFrames.isEmpty());

        // Step 2 frames -> advances ticks 0 and 1, then returns to PAUSED
        player.stepFrames(2);
        player.onClientTick();
        player.onClientTick();
        player.onClientTick(); // Extra tick after budget exhausted must not advance
        assertEquals(List.of("0@0.5|minecraft:torch", "1@1.5|minecraft:torch"), appliedFrames);
        assertEquals(TickTracePlayer.Mode.PAUSED, player.mode());
        assertEquals(2, player.currentFrameIndex());

        // Resume full-speed playback for remaining 2 ticks -> finishes cleanly
        player.resumeFullSpeed();
        assertEquals(TickTracePlayer.Mode.PLAYING, player.mode());
        player.onClientTick();
        player.onClientTick();
        assertEquals(4, appliedFrames.size());
        assertEquals(TickTracePlayer.Mode.IDLE, player.mode());
    }
}
