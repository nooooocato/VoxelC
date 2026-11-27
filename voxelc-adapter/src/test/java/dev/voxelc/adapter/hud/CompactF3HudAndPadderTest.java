package dev.voxelc.adapter.hud;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DetailedHudProvider;
import dev.voxelc.api.DiagnosticsProvider;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.GpuDiagnosticsReader;
import dev.voxelc.api.TelemetrySink;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompactF3HudAndPadderTest {

    @AfterEach
    void resetSpi() {
        DiagnosticsSpi.reset();
    }

    @Test
    void formatsFourLineCompactHudWithNaAndZeroAgentAllocationWhenDetached() {
        DiagnosticsSpi.reset();
        assertFalse(DiagnosticsSpi.isAgentAttached());
        assertSame(TelemetrySink.NO_OP, DiagnosticsSpi.telemetrySink());
        assertSame(DetailedHudProvider.NO_OP, DiagnosticsSpi.detailedHudProvider());

        CompactF3HudFormatter.CompactHudSnapshot snapshot = new CompactF3HudFormatter.CompactHudSnapshot(
                CapabilityEvaluator.BackendStatus.ACTIVE,
                DebugViewMode.SHADED,
                true,
                0.0,
                Double.NaN,
                1.25,
                128,
                16384,
                40960
        );

        // Even with detailedF3Mode=true, detached agent returns 4 compact lines with zero probe allocation.
        List<String> lines = CompactF3HudFormatter.buildHudLines(snapshot, true);
        assertEquals(CompactF3HudFormatter.COMPACT_LINE_COUNT, lines.size());
        assertTrue(lines.get(0).contains("Status: ACTIVE"));
        assertTrue(lines.get(0).contains("View: Shaded"));
        assertTrue(lines.get(0).contains("Suppress: ON"));
        assertTrue(lines.get(1).contains("Frame: n/a"));
        assertTrue(lines.get(1).contains("GPU: n/a"));
        assertTrue(lines.get(1).contains("CPU: 1.25 ms"));
        assertTrue(lines.get(2).contains("128/16384 sections"));
        assertTrue(lines.get(3).contains("Agent: detached"));
    }

    @Test
    void delegatesToDetailedHudProviderWhenF7EnabledAndAgentAttached() {
        DiagnosticsSpi.registerProvider(new DiagnosticsProvider() {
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
                        return List.of("[VoxelC|SYS] Agent Active", "[VoxelC|GPU] Total: 1.20 ms");
                    }
                };
            }

            @Override
            public GpuDiagnosticsReader gpuDiagnosticsReader() {
                return GpuDiagnosticsReader.NO_OP;
            }
        });

        CompactF3HudFormatter.CompactHudSnapshot snapshot = new CompactF3HudFormatter.CompactHudSnapshot(
                CapabilityEvaluator.BackendStatus.ACTIVE,
                DebugViewMode.SHADED,
                true,
                16.6,
                1.2,
                0.8,
                64,
                16384,
                2048
        );

        // F7 off -> 4 compact lines showing attached agent
        List<String> compact = CompactF3HudFormatter.buildHudLines(snapshot, false);
        assertEquals(4, compact.size());
        assertTrue(compact.get(3).contains("attached (test-agent)"));

        // F7 on -> delegates to DetailedHudProvider
        List<String> detailed = CompactF3HudFormatter.buildHudLines(snapshot, true);
        assertEquals(List.of("[VoxelC|SYS] Agent Active", "[VoxelC|GPU] Total: 1.20 ms"), detailed);
    }

    @Test
    void padsProportionalFontLinesByBothCharLengthAndPixelWidth() {
        // Proportional font: 'W' = 9px, 'i' = 2px, ' ' = 4px, others = 6px
        java.util.function.ToIntFunction<String> proportionalFont = s -> {
            int width = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                width += switch (c) {
                    case 'W' -> 9;
                    case 'i' -> 2;
                    case ' ' -> 4;
                    default -> 6;
                };
            }
            return width;
        };

        List<String> input = List.of("WWWW", "iiiiii", "ab");
        // Max chars = 6 ("iiiiii"), max pixels = 36 ("WWWW" = 4*9 = 36px)
        List<String> padded = F3LinePadder.padLines(input, proportionalFont);
        assertEquals(3, padded.size());
        for (String line : padded) {
            assertTrue(line.length() >= 6, "Expected char length >= 6: '" + line + "'");
            assertTrue(
                    proportionalFont.applyAsInt(line) >= 36,
                    "Expected pixel width >= 36: '" + line + "' (" + proportionalFont.applyAsInt(line) + "px)"
            );
        }
    }
}
