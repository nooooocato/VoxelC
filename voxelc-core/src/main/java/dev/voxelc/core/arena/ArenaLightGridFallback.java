package dev.voxelc.core.arena;

import dev.voxelc.schema.layout.SectionMetaLayout;
import java.nio.ByteBuffer;

/**
 * Pure stateless uniform-light fallback calculator for sections downgraded by the {@link
 * VmaRegionArena#LIGHT_GRID_VALVE_DISTANCE_CHUNKS} ({@code 16c}) / {@code >= 85%} LightGrid
 * pressure valve.
 *
 * <p>Computes per-{@code (lx, lz)} column max sky light across core {@code [1..16]^3} (folding top
 * halo {@code py=17} only when {@code py=16} is already sky-lit so solid cave roofs never leak) so
 * ocean and water sections on cardinal {@code RD + 1} edges preserve full surface {@code sky=15}
 * rather than collapsing to {@code 8–9} across underwater attenuation layers.
 */
final class ArenaLightGridFallback {

    private ArenaLightGridFallback() {}

    static int computeUniformLightByte(ByteBuffer lightGrid) {
        if (lightGrid == null || lightGrid.remaining() <= 0) {
            return 0;
        }
        int pos = lightGrid.position();
        if (lightGrid.remaining() >= SectionMetaLayout.LIGHT_GRID_BYTES_PER_SECTION) {
            long sumColMaxSky = 0L;
            int sunlitCols = 0;
            long sumBlock = 0L;
            int nonZeroBlock = 0;
            for (int pz = 1; pz <= 16; pz++) {
                int zOff = pz * 18;
                for (int px = 1; px <= 16; px++) {
                    int colMaxSky = 0;
                    int topCoreSky = 0;
                    for (int py = 1; py <= 16; py++) {
                        int val = lightGrid.get(pos + py * 324 + zOff + px) & 0xFF;
                        int blk = val & 0xF;
                        int sky = (val >>> 4) & 0xF;
                        if (blk != 0) {
                            sumBlock += blk;
                            nonZeroBlock++;
                        }
                        if (sky > colMaxSky) {
                            colMaxSky = sky;
                        }
                        if (py == 16) {
                            topCoreSky = sky;
                        }
                    }
                    if (topCoreSky > 0) {
                        int haloSky = (lightGrid.get(pos + 17 * 324 + zOff + px) >>> 4) & 0xF;
                        if (haloSky > colMaxSky) {
                            colMaxSky = haloSky;
                        }
                    }
                    if (colMaxSky > 0) {
                        sumColMaxSky += colMaxSky;
                        sunlitCols++;
                    }
                }
            }
            int avgBlock =
                    nonZeroBlock > 0
                            ? Math.clamp(Math.round((float) sumBlock / nonZeroBlock), 0, 15)
                            : 0;
            int avgSky =
                    sunlitCols > 0
                            ? Math.clamp(Math.round((float) sumColMaxSky / sunlitCols), 0, 15)
                            : 0;
            return avgBlock | (avgSky << 4);
        }
        int lim = lightGrid.limit();
        long sumBlock = 0L;
        long sumSky = 0L;
        int nonZero = 0;
        for (int i = pos; i < lim; i++) {
            int val = lightGrid.get(i) & 0xFF;
            if (val != 0) {
                sumBlock += val & 0xF;
                sumSky += (val >>> 4) & 0xF;
                nonZero++;
            }
        }
        if (nonZero == 0) {
            return 0;
        }
        int avgBlock = Math.clamp(Math.round((float) sumBlock / nonZero), 0, 15);
        int avgSky = Math.clamp(Math.round((float) sumSky / nonZero), 0, 15);
        return avgBlock | (avgSky << 4);
    }
}
