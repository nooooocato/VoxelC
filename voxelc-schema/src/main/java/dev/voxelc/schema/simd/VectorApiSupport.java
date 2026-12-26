package dev.voxelc.schema.simd;

/**
 * Runtime feature probe for the JDK 25 Vector API ({@code jdk.incubator.vector}).
 *
 * <p>Kernels referencing {@code jdk.incubator.vector.*} are isolated in separate classes that are
 * loaded lazily only when {@link #isAvailable()} returns {@code true}, guaranteeing seamless
 * fallback to 64-bit SWAR / scalar paths if a launcher omits {@code
 * --add-modules=jdk.incubator.vector}.
 */
public final class VectorApiSupport {

    private static final boolean AVAILABLE = detectVectorApi();

    private VectorApiSupport() {}

    private static boolean detectVectorApi() {
        try {
            if (ModuleLayer.boot().findModule("jdk.incubator.vector").isEmpty()) {
                return false;
            }
            Class.forName(
                    "jdk.incubator.vector.LongVector",
                    false,
                    VectorApiSupport.class.getClassLoader());
            return true;
        } catch (Throwable _) {
            return false;
        }
    }

    /**
     * Returns {@code true} if the {@code jdk.incubator.vector} incubator module is loaded and
     * explicit hardware SIMD kernels can be safely invoked.
     */
    public static boolean isAvailable() {
        return AVAILABLE;
    }
}
