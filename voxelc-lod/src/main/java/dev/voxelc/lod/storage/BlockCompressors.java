package dev.voxelc.lod.storage;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.ServiceLoader;

/**
 * Pure-JDK runtime discovery for {@link BlockCompressor} implementations (preferring {@link
 * ServiceLoader} {@link BlockCompressor.Provider}, then falling back to reflective {@link
 * MethodHandle} binding of {@code lz4-java} when present on a standalone child-JVM baker classpath
 * without {@code voxelc-adapter}).
 *
 * <p>Strictly zero compile-time dependency on {@code lz4-java} inside {@code :voxelc-lod}.
 */
public final class BlockCompressors {

    private static final String LZ4_FACTORY_CLASS = "net.jpountz.lz4.LZ4Factory";
    private static final String LZ4_COMPRESSOR_CLASS = "net.jpountz.lz4.LZ4Compressor";
    private static final String LZ4_SAFE_DECOMPRESSOR_CLASS = "net.jpountz.lz4.LZ4SafeDecompressor";

    private static volatile BlockCompressor cachedFast;
    private static volatile BlockCompressor cachedHigh;

    private BlockCompressors() {}

    /**
     * Resolves a runtime fast-mode {@link BlockCompressor} (live interactive flushes &amp; reads)
     * via {@link ServiceLoader} or reflective {@code lz4-java} discovery on the active classpath.
     */
    public static BlockCompressor discoverFast() {
        BlockCompressor cached = cachedFast;
        if (cached != null) {
            return cached;
        }
        BlockCompressor resolved = resolveFromServiceLoader(false);
        if (resolved == null) {
            resolved = tryReflectiveLz4(false);
        }
        if (resolved == null) {
            throw new IllegalStateException(
                    "No BlockCompressor available on classpath; inject one explicitly or include lz4-java.");
        }
        cachedFast = resolved;
        return resolved;
    }

    /**
     * Resolves a runtime high-compression (HC-6) {@link BlockCompressor} (offline child-JVM baker)
     * via {@link ServiceLoader} or reflective {@code lz4-java} discovery on the active classpath.
     */
    public static BlockCompressor discoverHigh() {
        BlockCompressor cached = cachedHigh;
        if (cached != null) {
            return cached;
        }
        BlockCompressor resolved = resolveFromServiceLoader(true);
        if (resolved == null) {
            resolved = tryReflectiveLz4(true);
        }
        if (resolved == null) {
            throw new IllegalStateException(
                    "No BlockCompressor available on classpath; inject one explicitly or include lz4-java.");
        }
        cachedHigh = resolved;
        return resolved;
    }

    private static BlockCompressor resolveFromServiceLoader(boolean highCompression) {
        for (BlockCompressor.Provider provider :
                ServiceLoader.load(
                        BlockCompressor.Provider.class, BlockCompressors.class.getClassLoader())) {
            BlockCompressor c =
                    highCompression ? provider.highCompressor() : provider.fastCompressor();
            if (c != null) {
                return c;
            }
        }
        return null;
    }

    private static BlockCompressor tryReflectiveLz4(boolean highCompression) {
        try {
            ClassLoader cl = BlockCompressors.class.getClassLoader();
            Class<?> factoryClass = Class.forName(LZ4_FACTORY_CLASS, false, cl);
            Class<?> compClass = Class.forName(LZ4_COMPRESSOR_CLASS, false, cl);
            Class<?> decompClass = Class.forName(LZ4_SAFE_DECOMPRESSOR_CLASS, false, cl);
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();

            Object factory =
                    lookup.findStatic(
                                    factoryClass,
                                    "fastestInstance",
                                    MethodType.methodType(factoryClass))
                            .invoke();
            Object compressor =
                    highCompression
                            ? lookup.findVirtual(
                                            factoryClass,
                                            "highCompressor",
                                            MethodType.methodType(compClass, int.class))
                                    .invoke(factory, 6)
                            : lookup.findVirtual(
                                            factoryClass,
                                            "fastCompressor",
                                            MethodType.methodType(compClass))
                                    .invoke(factory);
            Object decompressor =
                    lookup.findVirtual(
                                    factoryClass,
                                    "safeDecompressor",
                                    MethodType.methodType(decompClass))
                            .invoke(factory);

            MethodType bufOp =
                    MethodType.methodType(
                            int.class,
                            ByteBuffer.class,
                            int.class,
                            int.class,
                            ByteBuffer.class,
                            int.class,
                            int.class);
            MethodType arrOp =
                    MethodType.methodType(
                            int.class,
                            byte[].class,
                            int.class,
                            int.class,
                            byte[].class,
                            int.class,
                            int.class);

            MethodHandle compBuf =
                    lookup.findVirtual(compClass, "compress", bufOp).bindTo(compressor);
            MethodHandle compArr =
                    lookup.findVirtual(compClass, "compress", arrOp).bindTo(compressor);
            MethodHandle maxComp =
                    lookup.findVirtual(
                                    compClass,
                                    "maxCompressedLength",
                                    MethodType.methodType(int.class, int.class))
                            .bindTo(compressor);
            MethodHandle decompBuf =
                    lookup.findVirtual(decompClass, "decompress", bufOp).bindTo(decompressor);
            MethodHandle decompArr =
                    lookup.findVirtual(decompClass, "decompress", arrOp).bindTo(decompressor);
            return new ReflectiveLz4Compressor(compBuf, compArr, maxComp, decompBuf, decompArr);
        } catch (ClassNotFoundException _) {
            return null;
        } catch (Throwable ex) {
            throw new IllegalStateException("Failed to initialize runtime LZ4 BlockCompressor", ex);
        }
    }

    private record ReflectiveLz4Compressor(
            MethodHandle compBuf,
            MethodHandle compArr,
            MethodHandle maxComp,
            MethodHandle decompBuf,
            MethodHandle decompArr)
            implements BlockCompressor {

        @Override
        public int compress(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            try {
                return (int) compBuf.invokeExact(src, srcOff, srcLen, dst, dstOff, maxDstLen);
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalStateException("LZ4 ByteBuffer compress failed", ex);
            }
        }

        @Override
        public int decompress(
                ByteBuffer src, int srcOff, int srcLen, ByteBuffer dst, int dstOff, int maxDstLen) {
            try {
                return (int) decompBuf.invokeExact(src, srcOff, srcLen, dst, dstOff, maxDstLen);
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalStateException("LZ4 ByteBuffer decompress failed", ex);
            }
        }

        @Override
        public int maxCompressedLength(int inputLength) {
            try {
                return (int) maxComp.invokeExact(inputLength);
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalStateException("LZ4 maxCompressedLength failed", ex);
            }
        }

        @Override
        public int compress(
                byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
            try {
                return (int) compArr.invokeExact(src, srcOff, srcLen, dst, dstOff, maxDstLen);
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalStateException("LZ4 byte[] compress failed", ex);
            }
        }

        @Override
        public int decompress(
                byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDstLen) {
            try {
                return (int) decompArr.invokeExact(src, srcOff, srcLen, dst, dstOff, maxDstLen);
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalStateException("LZ4 byte[] decompress failed", ex);
            }
        }
    }
}
