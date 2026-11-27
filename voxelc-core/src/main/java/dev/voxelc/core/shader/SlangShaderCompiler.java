package dev.voxelc.core.shader;

import io.github.refux.slang.ComponentType;
import io.github.refux.slang.EntryPoint;
import io.github.refux.slang.GlobalSession;
import io.github.refux.slang.Module;
import io.github.refux.slang.Session;
import io.github.refux.slang.SessionBuilder;
import io.github.refux.slang.Slang;
import io.github.refux.slang.SlangException;
import io.github.refux.slang.Stage;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Runtime Slang shader compiler backed by {@code io.github.refux:slang-java}.
 *
 * <p>Compiles VoxelC Slang modules from classpath resources ({@code assets/voxelc/shaders/})
 * or in-memory sources into SPIR-V 1.5 (or GLSL 460) with explicit capability atoms,
 * column-major matrix layout, and specialization macros.
 */
public final class SlangShaderCompiler implements AutoCloseable {

    private final GlobalSession globalSession;
    private final ClassLoader classLoader;
    private final String resourceRoot;
    private boolean closed;

    /**
     * Creates a new compiler using the default classpath shader root
     * ({@code assets/voxelc/shaders/}).
     */
    public SlangShaderCompiler() {
        this(SlangShaderCompiler.class.getClassLoader(),
                ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT);
    }

    /**
     * Creates a new compiler with an explicit class loader and shader resource root.
     *
     * @param classLoader  class loader used to resolve shader resources
     * @param resourceRoot classpath prefix (e.g. {@code "assets/voxelc/shaders/"})
     */
    public SlangShaderCompiler(ClassLoader classLoader, String resourceRoot) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourceRoot = Objects.requireNonNull(resourceRoot, "resourceRoot");
        this.globalSession = Slang.createGlobalSession();
    }

    /**
     * Compiles a classpath Slang module and entry point using the provided options.
     *
     * @param moduleName classpath-relative module name (e.g. {@code "passes/clear"})
     * @param entryPoint shader entry point function name
     * @param stage      shader stage (or {@code null} to use the {@code [shader(...)]} attribute)
     * @param options    compilation options
     * @return compiled shader bytecode and diagnostics
     * @throws ShaderCompilationException if compilation or linking fails
     */
    public CompiledShader compileModule(
            String moduleName,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options) {
        return executeCompile(
                moduleName,
                entryPoint,
                stage,
                options,
                Map.of(),
                session -> session.loadModule(moduleName));
    }

    /**
     * Compiles an in-memory Slang source module that may import classpath common modules.
     *
     * @param moduleName logical module name
     * @param source     Slang source code
     * @param entryPoint shader entry point function name
     * @param stage      shader stage (or {@code null} to use the {@code [shader(...)]} attribute)
     * @param options    compilation options
     * @return compiled shader bytecode and diagnostics
     * @throws ShaderCompilationException if compilation or linking fails
     */
    public CompiledShader compileSource(
            String moduleName,
            String source,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options) {
        Objects.requireNonNull(source, "source");
        return executeCompile(
                moduleName,
                entryPoint,
                stage,
                options,
                Map.of(moduleName + ".slang", source),
                session -> session.loadModuleFromSource(moduleName, source));
    }

    private CompiledShader executeCompile(
            String moduleName,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options,
            Map<String, String> overlay,
            Function<Session, Module> moduleLoader) {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(entryPoint, "entryPoint");
        Objects.requireNonNull(options, "options");
        ensureOpen();

        List<String> diagnostics = new ArrayList<>();
        try (Session session = createSession(options, overlay, diagnostics);
             Module module = moduleLoader.apply(session)) {
            return linkAndEmit(session, module, moduleName, entryPoint, stage, options, diagnostics);
        } catch (ShaderCompilationException e) {
            throw e;
        } catch (SlangException e) {
            throw new ShaderCompilationException(
                    moduleName, e.getMessage(), String.join("\n", diagnostics), e);
        }
    }

    /**
     * Returns the Slang compiler build tag string for diagnostics and logging.
     *
     * @return Slang build version tag
     */
    public String slangBuildTag() {
        ensureOpen();
        return globalSession.buildTagString();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            globalSession.close();
        }
    }

    private Session createSession(
            ShaderCompileOptions options,
            Map<String, String> overlaySources,
            List<String> diagnostics) {
        SessionBuilder builder = globalSession.newSession()
                .target(options.target(), targetOpts -> targetOpts.profile(options.profile()))
                .matrixLayout(options.matrixLayout())
                .optimization(options.optimizationLevel())
                .searchPath(Path.of("."))
                .fileSystem(new ClasspathSlangFileSystem(classLoader, resourceRoot, overlaySources))
                .onDiagnostics(diagnostics::add);

        for (String capability : options.capabilities()) {
            builder.capability(capability);
        }
        for (Map.Entry<String, String> entry : options.defines().entrySet()) {
            builder.define(entry.getKey(), entry.getValue());
        }
        return builder.create();
    }

    private CompiledShader linkAndEmit(
            Session session,
            Module module,
            String moduleName,
            String entryPointName,
            Stage stage,
            ShaderCompileOptions options,
            List<String> diagnostics) {
        try (EntryPoint entryPoint = stage == null
                ? module.entryPoint(entryPointName)
                : module.entryPoint(entryPointName, stage);
             ComponentType composed = session.composite(module, entryPoint);
             ComponentType linked = composed.link()) {
            byte[] code = linked.entryPointCode(0, 0);
            if (code == null || code.length == 0) {
                throw new ShaderCompilationException(
                        moduleName,
                        "Entry point '" + entryPointName + "' produced empty output",
                        String.join("\n", diagnostics));
            }
            return new CompiledShader(
                    moduleName, entryPointName, options.target(), code, diagnostics);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("SlangShaderCompiler has been closed");
        }
    }
}
