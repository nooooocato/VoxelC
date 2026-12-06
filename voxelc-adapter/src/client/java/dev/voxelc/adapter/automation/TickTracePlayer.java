package dev.voxelc.adapter.automation;

import java.util.Objects;

/**
 * Deterministic tick-trace playback state machine supporting full-speed replay and frame-stepped
 * execution ({@link #stepFrames(int)}), automatically rolling back prior world state before
 * replaying so repeated runs are 100% reproducible.
 */
public final class TickTracePlayer {

    /** Playback state machine mode. */
    public enum Mode {
        IDLE,
        PLAYING,
        PAUSED
    }

    /** Execution sink applying rollback and per-tick trace frames onto the active world. */
    public interface PlaybackSink {
        /** Resets prior automation mutations via {@link UndoSnapshotJournal} before replay begins. */
        void rollbackBeforeReplay();

        /** Applies one recorded {@link TickTraceRecorder.TickFrame}. */
        void applyTickFrame(TickTraceRecorder.TickFrame frame);
    }

    private final PlaybackSink sink;
    private Mode mode = Mode.IDLE;
    private TickTraceRecorder.TraceRecording activeRecording;
    private int currentIndex;
    private int remainingStepBudget;

    /**
     * Creates a tick-trace player delegating state updates to {@code sink}.
     *
     * @param sink playback sink
     */
    public TickTracePlayer(PlaybackSink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /** Starts full-speed deterministic playback after triggering full-state rollback. */
    public synchronized void startPlaying(TickTraceRecorder.TraceRecording recording) {
        prepareReplay(recording);
        this.mode = activeRecording.frames().isEmpty() ? Mode.IDLE : Mode.PLAYING;
        this.remainingStepBudget = 0;
    }

    /** Loads a trace in {@link Mode#PAUSED} after rollback, awaiting {@link #stepFrames(int)}. */
    public synchronized void startStepped(TickTraceRecorder.TraceRecording recording) {
        prepareReplay(recording);
        this.mode = activeRecording.frames().isEmpty() ? Mode.IDLE : Mode.PAUSED;
        this.remainingStepBudget = 0;
    }

    /** Advances exactly {@code count} ticks while paused, then holds automatically at {@link Mode#PAUSED}. */
    public synchronized void stepFrames(int count) {
        if (activeRecording == null || mode == Mode.IDLE || count <= 0) {
            return;
        }
        this.mode = Mode.PAUSED;
        this.remainingStepBudget += count;
    }

    /** Pauses active full-speed playback at the current tick. */
    public synchronized void pause() {
        if (mode == Mode.PLAYING) {
            mode = Mode.PAUSED;
            remainingStepBudget = 0;
        }
    }

    /** Resumes full-speed playback from the current paused tick. */
    public synchronized void resumeFullSpeed() {
        if (activeRecording != null && currentIndex < activeRecording.frames().size()) {
            mode = Mode.PLAYING;
            remainingStepBudget = 0;
        }
    }

    /** Stops playback and returns to {@link Mode#IDLE}. */
    public synchronized void stop() {
        mode = Mode.IDLE;
        activeRecording = null;
        currentIndex = 0;
        remainingStepBudget = 0;
    }

    /** Advances one tick according to the current playback mode and step budget. */
    public synchronized void onClientTick() {
        if (activeRecording == null || mode == Mode.IDLE) {
            return;
        }
        if (mode == Mode.PAUSED && remainingStepBudget <= 0) {
            return;
        }
        if (currentIndex >= activeRecording.frames().size()) {
            stop();
            return;
        }
        TickTraceRecorder.TickFrame frame = activeRecording.frames().get(currentIndex++);
        if (mode == Mode.PAUSED) {
            remainingStepBudget--;
        }
        sink.applyTickFrame(frame);
        if (currentIndex >= activeRecording.frames().size()) {
            mode = Mode.IDLE;
            remainingStepBudget = 0;
        }
    }

    /** @return current playback mode. */
    public synchronized Mode mode() {
        return mode;
    }

    /** @return index of the next frame to execute. */
    public synchronized int currentFrameIndex() {
        return currentIndex;
    }

    /** @return total frame count in the active trace, or {@code 0} when idle. */
    public synchronized int totalFrames() {
        return activeRecording != null ? activeRecording.frames().size() : 0;
    }

    private void prepareReplay(TickTraceRecorder.TraceRecording recording) {
        Objects.requireNonNull(recording, "recording");
        sink.rollbackBeforeReplay();
        this.activeRecording = recording;
        this.currentIndex = 0;
    }
}
