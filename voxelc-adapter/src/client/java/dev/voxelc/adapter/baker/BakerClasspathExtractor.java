package dev.voxelc.adapter.baker;

import dev.voxelc.api.VoxelCApi;
import dev.voxelc.lod.baker.HeadlessMcaBakerMain;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.jpountz.lz4.LZ4Factory;

/**
 * Resolves and extracts a standalone pure-JDK classpath for {@link HeadlessMcaBakerMain} under both
 * dev Loom exploded builds and production Fabric Jar-in-Jar ({@code remapJar}) packaging (Track
 * {@code U3} {@code FR-5}).
 *
 * <p>Extracts hash-named nested {@code META-INF/jars/*.jar} artifacts into {@code
 * <gameDir>/voxelc/baker/} and constructs an explicit {@code -cp} containing strictly pure-JDK
 * baker libraries ({@code voxelc-lod}, {@code voxelc-schema}, {@code voxelc-api}, {@code lz4-java},
 * {@code slf4j}) with zero {@code voxelc.jar}, {@code voxelc-core.jar}, {@code minecraft}, {@code
 * fabric-loader}, or {@code renderpearl} JARs.
 */
public final class BakerClasspathExtractor {

    private BakerClasspathExtractor() {}

    /** Resolved standalone child-JVM classpath plus extracted JAR manifest. */
    public record ResolvedClasspath(List<Path> entries, String classpathString) {
        public ResolvedClasspath {
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            Objects.requireNonNull(classpathString, "classpathString");
        }
    }

    /**
     * Resolves the standalone child-JVM classpath from the active JVM's {@link CodeSource}
     * locations (supporting both Fabric Jar-in-Jar and Loom dev exploded directories), extracting
     * nested JARs into {@code bakerDir} ({@code <gameDir>/voxelc/baker/}).
     */
    public static ResolvedClasspath resolveStandaloneClasspath(Path bakerDir) throws IOException {
        Objects.requireNonNull(bakerDir, "bakerDir");
        Files.createDirectories(bakerDir);
        Set<Path> cp = new LinkedHashSet<>();

        Path modJarLoc = codeSourcePath(BakerClasspathExtractor.class);
        Path lodLoc = codeSourcePath(HeadlessMcaBakerMain.class);
        Path schemaLoc = codeSourcePath(PackedNodeKey.class);
        Path apiLoc = codeSourcePath(VoxelCApi.class);
        Path lz4Loc = codeSourcePath(LZ4Factory.class);

        if (modJarLoc != null && Files.isRegularFile(modJarLoc) && isJarPath(modJarLoc)) {
            extractNestedJarsInto(modJarLoc, bakerDir, cp);
        }
        addIfPureEntry(lodLoc, bakerDir, cp);
        addIfPureEntry(schemaLoc, bakerDir, cp);
        addIfPureEntry(apiLoc, bakerDir, cp);
        addIfPureEntry(lz4Loc, bakerDir, cp);

        // Optional runtime logging companion if present on the current JVM (never MC / Fabric /
        // core / adapter).
        addOptionalClassCodeSource("org.slf4j.Logger", bakerDir, cp);

        pruneStaleExtractedJars(bakerDir, cp);
        return buildResult(cp);
    }

    /**
     * Extracts hash-named copies of {@code modJar} and its nested {@code META-INF/jars/*.jar}
     * Fabric Jar-in-Jar libraries into {@code bakerDir}, appending {@code extraRuntimeJars} (e.g.,
     * {@code lz4-java}) to produce a standalone {@code -cp} with zero MC/Fabric JARs.
     */
    public static ResolvedClasspath extractFromModJar(
            Path modJar, Path bakerDir, List<Path> extraRuntimeJars) throws IOException {
        Objects.requireNonNull(modJar, "modJar");
        Objects.requireNonNull(bakerDir, "bakerDir");
        if (!Files.isRegularFile(modJar)) {
            throw new IOException("Mod JAR does not exist: " + modJar);
        }
        Files.createDirectories(bakerDir);
        Set<Path> cp = new LinkedHashSet<>();
        extractNestedJarsInto(modJar, bakerDir, cp);
        if (extraRuntimeJars != null) {
            for (Path extra : extraRuntimeJars) {
                addIfPureEntry(extra, bakerDir, cp);
            }
        }
        pruneStaleExtractedJars(bakerDir, cp);
        return buildResult(cp);
    }

    /**
     * Returns {@code true} if {@code path} is a forbidden host/GPU/mod artifact ({@code
     * minecraft-*}, {@code fabric-*}, {@code renderpearl*}, {@code lwjgl*}, {@code slang-java*},
     * {@code joml*}, {@code voxelc-core*}, {@code voxelc-texture*}, {@code
     * voxelc-shader-compiler*}, {@code voxelc-agent*}, {@code voxelc-debug-*}, or the outer {@code
     * voxelc.jar} / {@code voxelc-<ver>.jar} mod JAR).
     */
    public static boolean isForbiddenHostJar(Path path) {
        if (path == null) {
            return true;
        }
        String name =
                path.getFileName() != null
                        ? path.getFileName().toString().toLowerCase(Locale.ROOT)
                        : "";
        if (name.contains("minecraft-")
                || name.contains("fabric-loader")
                || name.contains("fabric-api")
                || name.contains("intermediary")
                || name.contains("renderpearl")
                || name.contains("lwjgl")
                || name.contains("slang-java")
                || name.contains("joml")
                || name.contains("voxelc-core")
                || name.contains("voxelc-adapter")
                || name.contains("voxelc-texture")
                || name.contains("voxelc-shader-compiler")
                || name.contains("voxelc-agent")
                || name.contains("voxelc-debug-")) {
            return true;
        }
        if (name.equals("voxelc.jar")) {
            return true;
        }
        if (name.startsWith("voxelc-")
                && !name.startsWith("voxelc-lod")
                && !name.startsWith("voxelc-schema")
                && !name.startsWith("voxelc-api")) {
            return true;
        }
        return false;
    }

    private static void extractNestedJarsInto(Path modJar, Path bakerDir, Set<Path> cp)
            throws IOException {
        try (JarFile jf = new JarFile(modJar.toFile())) {
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()
                        || !name.startsWith("META-INF/jars/")
                        || !name.endsWith(".jar")) {
                    continue;
                }
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                if (fileName.isEmpty() || fileName.contains("\\") || fileName.contains("..")) {
                    continue;
                }
                if (isForbiddenHostJar(Path.of(fileName))) {
                    continue;
                }
                byte[] jarBytes;
                try (InputStream in = jf.getInputStream(entry)) {
                    jarBytes = in.readAllBytes();
                }
                Path extracted = writeHashNamed(fileName, jarBytes, bakerDir);
                cp.add(extracted);
            }
        }
    }

    private static void addOptionalClassCodeSource(String className, Path bakerDir, Set<Path> cp)
            throws IOException {
        try {
            Class<?> cls =
                    Class.forName(className, false, BakerClasspathExtractor.class.getClassLoader());
            addIfPureEntry(codeSourcePath(cls), bakerDir, cp);
        } catch (ClassNotFoundException _) {
            // Optional runtime dependency absent in isolated unit tests.
        }
    }

    private static void addIfPureEntry(Path p, Path bakerDir, Set<Path> cp) throws IOException {
        if (p == null || !Files.exists(p) || isForbiddenHostJar(p)) {
            return;
        }
        if (Files.isRegularFile(p) && isJarPath(p)) {
            cp.add(copyHashNamed(p, bakerDir));
        } else {
            cp.add(p.toAbsolutePath().normalize());
        }
    }

    private static Path copyHashNamed(Path srcJar, Path bakerDir) throws IOException {
        byte[] bytes = Files.readAllBytes(srcJar);
        return writeHashNamed(srcJar.getFileName().toString(), bytes, bakerDir);
    }

    private static Path writeHashNamed(String origFileName, byte[] bytes, Path bakerDir)
            throws IOException {
        if (origFileName == null
                || origFileName.isEmpty()
                || origFileName.contains("/")
                || origFileName.contains("\\")
                || origFileName.contains("..")) {
            throw new IOException("Unsafe nested JAR filename: " + origFileName);
        }
        String hash8 = sha256Hex8(bytes);
        String stem =
                origFileName.endsWith(".jar")
                        ? origFileName.substring(0, origFileName.length() - 4)
                        : origFileName;
        Path normBakerDir = bakerDir.toAbsolutePath().normalize();
        Path dest = normBakerDir.resolve(stem + "-" + hash8 + ".jar").normalize();
        if (!dest.startsWith(normBakerDir)) {
            throw new IOException("Resolved extracted JAR escapes baker directory: " + dest);
        }
        if (Files.isRegularFile(dest) && Files.size(dest) == bytes.length) {
            return dest;
        }
        Path tmp = normBakerDir.resolve(stem + "-" + hash8 + ".jar.tmp").normalize();
        if (!tmp.startsWith(normBakerDir)) {
            throw new IOException("Resolved temp JAR escapes baker directory: " + tmp);
        }
        Files.write(tmp, bytes);
        try {
            Files.move(
                    tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        }
        return dest;
    }

    private static void pruneStaleExtractedJars(Path bakerDir, Set<Path> activeEntries) {
        if (bakerDir == null || !Files.isDirectory(bakerDir)) {
            return;
        }
        try (var stream = Files.list(bakerDir)) {
            stream.filter(Files::isRegularFile)
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        if (!name.endsWith(".jar") && !name.endsWith(".jar.tmp")) {
                            return;
                        }
                        Path norm = p.toAbsolutePath().normalize();
                        if (!activeEntries.contains(norm)) {
                            try {
                                Files.deleteIfExists(norm);
                            } catch (IOException _) {
                                // Best-effort cleanup; active Windows child JVM may still lock a
                                // prior jar.
                            }
                        }
                    });
        } catch (IOException _) {
            // Best-effort stale JAR cleanup.
        }
    }

    private static ResolvedClasspath buildResult(Set<Path> cp) {
        List<Path> list = new ArrayList<>(cp);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(File.pathSeparatorChar);
            }
            sb.append(list.get(i).toAbsolutePath().normalize());
        }
        return new ResolvedClasspath(list, sb.toString());
    }

    static Path codeSourcePath(Class<?> cls) {
        CodeSource cs =
                cls.getProtectionDomain() != null
                        ? cls.getProtectionDomain().getCodeSource()
                        : null;
        URL loc = cs != null ? cs.getLocation() : null;
        if (loc == null) {
            return null;
        }
        try {
            URI uri = loc.toURI();
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return Path.of(uri).toAbsolutePath().normalize();
            }
            String raw = uri.toString();
            if (raw.startsWith("jar:file:")) {
                int bang = raw.indexOf('!');
                String inner = bang > 4 ? raw.substring(4, bang) : raw.substring(4);
                return Path.of(URI.create(inner)).toAbsolutePath().normalize();
            }
            return null;
        } catch (URISyntaxException | IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean isJarPath(Path p) {
        String name =
                p.getFileName() != null ? p.getFileName().toString().toLowerCase(Locale.ROOT) : "";
        return name.endsWith(".jar") || name.endsWith(".zip");
    }

    private static String sha256Hex8(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return String.format(
                    Locale.ROOT,
                    "%02x%02x%02x%02x",
                    digest[0] & 0xFF,
                    digest[1] & 0xFF,
                    digest[2] & 0xFF,
                    digest[3] & 0xFF);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
