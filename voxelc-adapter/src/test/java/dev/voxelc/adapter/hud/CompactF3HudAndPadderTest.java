package dev.voxelc.adapter.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.TelemetrySink;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import java.util.List;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CompactF3HudAndPadderTest {

    @AfterEach
    void resetSpi() {
        DiagnosticsSpi.reset();
    }

    @Test
    void formatsCompactHudAndReflectsF7ToggleVisiblyWhenAgentDetached() {
        DiagnosticsSpi.reset();
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertSame(TelemetrySink.NO_OP, DiagnosticsSpi.telemetrySink());
        assertSame(DetailedHudProvider.NO_OP, DiagnosticsSpi.detailedHudProvider());

        CompactF3HudFormatter.CompactHudSnapshot snapshot =
                new CompactF3HudFormatter.CompactHudSnapshot(
                        CapabilityEvaluator.BackendStatus.ACTIVE,
                        DebugViewMode.SHADED,
                        true,
                        0.0,
                        Double.NaN,
                        1.25,
                        128,
                        16384,
                        40960);

        // F7 OFF -> 4 compact lines showing detail=OFF
        List<String> offLines = CompactF3HudFormatter.buildHudLines(snapshot, false);
        assertEquals(CompactF3HudFormatter.COMPACT_LINE_COUNT, offLines.size());
        assertTrue(offLines.getFirst().contains("Status: ACTIVE"));
        assertTrue(offLines.getFirst().contains("View: Shaded"));
        assertTrue(offLines.getFirst().contains("Suppress: ON"));
        assertTrue(offLines.get(1).contains("Frame: n/a"));
        assertTrue(offLines.get(1).contains("GPU: n/a"));
        assertTrue(offLines.get(1).contains("CPU: 1.25 ms"));
        assertTrue(offLines.get(2).contains("128/16384 sections"));
        assertTrue(offLines.get(3).contains("Agent: detached"));
        assertTrue(offLines.get(3).contains("detail=OFF"));

        // F7 ON while detached -> strictly 4 lines, visibly reflects detail=ON without error/diag
        // dump
        List<String> onLines = CompactF3HudFormatter.buildHudLines(snapshot, true);
        assertEquals(CompactF3HudFormatter.COMPACT_LINE_COUNT, onLines.size());
        assertTrue(onLines.get(3).contains("detail=ON"));
        assertFalse(onLines.stream().anyMatch(line -> line.contains("[VoxelC|DIAG]")));
    }

    @Test
    void keepsStrictlyFourLinesAndDoesNotDumpErrorStringsIntoF3() {
        DiagnosticsSpi.reset();
        CompactF3HudFormatter.CompactHudSnapshot failed =
                new CompactF3HudFormatter.CompactHudSnapshot(
                        CapabilityEvaluator.BackendStatus.INIT_FAILED,
                        DebugViewMode.OFF,
                        false,
                        16.6,
                        Double.NaN,
                        0.5,
                        0,
                        16384,
                        0,
                        "FALLBACK_ERROR",
                        "Slang compile failed: missing slangc");

        List<String> lines = CompactF3HudFormatter.buildHudLines(failed, false);
        assertEquals(CompactF3HudFormatter.COMPACT_LINE_COUNT, lines.size());
        assertTrue(lines.getFirst().contains("Status: INIT_FAILED"));
        assertFalse(lines.stream().anyMatch(line -> line.contains("Slang compile failed")));
        assertFalse(lines.stream().anyMatch(line -> line.contains("FALLBACK_ERROR")));
        assertFalse(lines.stream().anyMatch(line -> line.contains("[VoxelC|DIAG]")));
    }

    @Test
    void delegatesToDetailedHudProviderWhenF7EnabledAndAgentAttached() {
        DiagnosticsSpi.registerProvider(
                new DiagnosticsProvider() {
                    @Override
                    public String providerId() {
                        return "test-agent";
                    }

                    @Override
                    public TelemetrySink telemetrySink() {
                        return TelemetrySink.NO_OP;
                    }

                    @Override
                    public DetailedHudProvider detailedHudProvider() {
                        return new DetailedHudProvider() {
                            @Override
                            public boolean isAvailable() {
                                return true;
                            }

                            @Override
                            public List<String> buildDetailedLines() {
                                return List.of(
                                        "[VoxelC|SYS] Agent Active", "[VoxelC|GPU] Total: 1.20 ms");
                            }
                        };
                    }

                    @Override
                    public GpuDiagnosticsReader gpuDiagnosticsReader() {
                        return GpuDiagnosticsReader.NO_OP;
                    }
                });

        CompactF3HudFormatter.CompactHudSnapshot snapshot =
                new CompactF3HudFormatter.CompactHudSnapshot(
                        CapabilityEvaluator.BackendStatus.ACTIVE,
                        DebugViewMode.SHADED,
                        true,
                        16.6,
                        1.2,
                        0.8,
                        64,
                        16384,
                        2048);

        // F7 off -> 4 compact lines showing attached agent
        List<String> compact = CompactF3HudFormatter.buildHudLines(snapshot, false);
        assertEquals(4, compact.size());
        assertTrue(compact.get(3).contains("attached (test-agent)"));

        // F7 on -> delegates to DetailedHudProvider
        List<String> detailed = CompactF3HudFormatter.buildHudLines(snapshot, true);
        assertEquals(List.of("[VoxelC|SYS] Agent Active", "[VoxelC|GPU] Total: 1.20 ms"), detailed);
    }

    @Test
    void formatsPoolUtilizationsAndPausedBadgeWhenAdmissionPaused() {
        CompactF3HudFormatter.CompactHudSnapshot paused =
                new CompactF3HudFormatter.CompactHudSnapshot(
                        CapabilityEvaluator.BackendStatus.ACTIVE,
                        DebugViewMode.SHADED,
                        true,
                        16.6,
                        1.2,
                        0.8,
                        222_822,
                        262_144,
                        100_000,
                        87,
                        42,
                        91,
                        true,
                        "",
                        "");
        List<String> lines = CompactF3HudFormatter.buildCompactLines(paused, false);
        assertEquals(4, lines.size());
        assertTrue(lines.get(2).contains("222822/262144 sections"));
        assertTrue(lines.get(2).contains("vox=87%"));
        assertTrue(lines.get(2).contains("gen=42%"));
        assertTrue(lines.get(2).contains("lgt=91%"));
        assertTrue(lines.get(2).contains("[PAUSED]"));
    }

    @Test
    void padsProportionalFontLinesByBothCharLengthAndPixelWidth() {
        ToIntFunction<String> proportionalFont =
                s -> {
                    int width = 0;
                    for (int i = 0; i < s.length(); i++) {
                        char c = s.charAt(i);
                        width +=
                                switch (c) {
                                    case 'W' -> 9;
                                    case 'i' -> 2;
                                    case ' ' -> 4;
                                    default -> 6;
                                };
                    }
                    return width;
                };

        List<String> input = List.of("WWWW", "iiiiii", "ab");
        List<String> padded = F3LinePadder.padLines(input, proportionalFont);
        assertEquals(3, padded.size());
        for (String line : padded) {
            assertTrue(line.length() >= 6, "Expected char length >= 6: '" + line + "'");
            assertTrue(
                    proportionalFont.applyAsInt(line) >= 36,
                    "Expected pixel width >= 36: '"
                            + line
                            + "' ("
                            + proportionalFont.applyAsInt(line)
                            + "px)");
        }
    }
}
