/**
 * Isolated Lane-4 {@code e2a-live} sign-off gate thresholds (pure constants; zero logic).
 *
 * <p>Edits to this file are guarded in CI by the {@code [GATE-EDIT]} diff-guard so performance,
 * drop, VRAM, flush, or visual gates cannot be silently weakened during bug fixes or tuning.
 */
public final class E2aGateThresholds {

    /** Minimum raw (unadjusted) 1% Low FPS required for {@code PASS}. */
    public static final double MIN_RAW_ONE_PERCENT_LOW_FPS = 60.0;

    /**
     * Lower bound of raw 1% Low FPS eligible for {@code INCONCLUSIVE_HOST_NOISE} (exit 2,
     * {@code passed=false}, strictly blocks sign-off) when VoxelC RT P99 and allocation rate
     * are both within budget. Anything strictly below this floor is always a hard {@code FAIL}.
     */
    public static final double INCONCLUSIVE_HOST_NOISE_FLOOR_FPS = 45.0;

    /** Maximum VoxelC render-thread P99 frame time in milliseconds. */
    public static final double MAX_RT_VOXELC_P99_MS = 1.5;

    /** Wall-frame duration threshold in milliseconds defining a stutter spike. */
    public static final double SPIKE_THRESHOLD_MS = 50.0;

    /** Maximum raw {@code > 50 ms} wall-frame spikes permitted for {@code PASS}. */
    public static final int MAX_RAW_SPIKES_OVER_50_MS = 0;

    /** Diagnostic RT attribution threshold in milliseconds (reporting only; never excuses raw spikes). */
    public static final double VOXELC_SPIKE_ATTRIBUTION_RT_MS = 5.0;

    /** Maximum VoxelC-attributed {@code > 50 ms} spikes permitted (always hard {@code FAIL}). */
    public static final int MAX_VOXELC_ATTRIBUTED_SPIKES_OVER_50_MS = 0;

    /** Maximum dropped telemetry frames permitted between consecutive polled frame indices. */
    public static final int MAX_DROPPED_FRAME_COUNT = 0;

    /** Maximum VoxelC client heap allocation rate in MiB/s. */
    public static final double MAX_GC_ALLOC_MB_PER_SEC = 150.0;

    /** Maximum {@code .vclod5} disk write amplification ratio. */
    public static final double MAX_VCLOD_WRITE_AMP = 3.0;

    /** Maximum graceful world-exit flush latency in milliseconds. */
    public static final double MAX_EXIT_FLUSH_MS = 100.0;

    /** Maximum VMA VRAM budget on 8 GB GPUs in MiB ({@code 2.45 GiB == 2508.8 MiB}). */
    public static final double MAX_VRAM_8GB_MIB = 2508.8;

    /** Minimum frame samples required for a statistically valid Lane-4 run. */
    public static final int MIN_SAMPLE_COUNT = 300;

    /** Minimum Leg-A moving-world flight duration in seconds required for sign-off eligibility. */
    public static final int MIN_SIGNOFF_FLIGHT_SECONDS = 30;

    /** Maximum settled horizon holes permitted. */
    public static final int MAX_HORIZON_HOLE_COUNT = 0;

    /** Maximum VoxelC Vulkan Validation Layer errors permitted. */
    public static final int MAX_VVL_ERRORS = 0;

    /** Maximum live VGPR budget across hot production passes. */
    public static final int MAX_HOT_VGPR = 64;

    /** Maximum explicit spill / local memory bytes permitted across production shaders. */
    public static final long MAX_LOCAL_MEM_BYTES = 0L;

    /**
     * Maximum transient LOD ring mismatch slots tolerated during active {@code >= 90 m/s} flight
     * (strictly requiring {@code fwdHolePx == 0} and {@code settledRingMis == 0} after 250 ms settle).
     */
    public static final int MAX_FAST_FLIGHT_FWD_RING_MIS = 24;

    /** Minimum FPS cap value treated as uncapped ({@code 0} or {@code >= 260}). */
    public static final int MIN_UNCAPPED_MAX_FPS = 260;

    /** Minimum STW GC pause duration in milliseconds per spike required for host-noise coincidence. */
    public static final long MIN_STW_GC_MS_PER_COINCIDENT_SPIKE = 25L;

    private E2aGateThresholds() {
    }
}
