package dev.voxelc.compiler.api;

/** Unchecked exception thrown when shader compilation or linking fails. */
public final class ShaderCompilationException extends RuntimeException {

    private final String moduleName;
    private final String diagnostics;

    /**
     * Creates a new shader compilation exception.
     *
     * @param moduleName logical shader module name
     * @param message concise summary of the failure
     * @param diagnostics raw compiler diagnostic output, or empty if unavailable
     */
    public ShaderCompilationException(String moduleName, String message, String diagnostics) {
        super(formatMessage(moduleName, message, diagnostics));
        this.moduleName = moduleName;
        this.diagnostics = diagnostics == null ? "" : diagnostics;
    }

    /**
     * Creates a new shader compilation exception with an underlying cause.
     *
     * @param moduleName logical shader module name
     * @param message concise summary of the failure
     * @param diagnostics raw compiler diagnostic output, or empty if unavailable
     * @param cause underlying exception thrown by the compiler backend
     */
    public ShaderCompilationException(
            String moduleName, String message, String diagnostics, Throwable cause) {
        super(formatMessage(moduleName, message, diagnostics), cause);
        this.moduleName = moduleName;
        this.diagnostics = diagnostics == null ? "" : diagnostics;
    }

    /**
     * Returns the logical module name that failed to compile.
     *
     * @return module name
     */
    public String moduleName() {
        return moduleName;
    }

    /**
     * Returns the raw compiler diagnostics, if any.
     *
     * @return diagnostic text (never {@code null})
     */
    public String diagnostics() {
        return diagnostics;
    }

    private static String formatMessage(String moduleName, String message, String diagnostics) {
        if (diagnostics == null || diagnostics.isBlank()) {
            return "Shader compilation failed for '" + moduleName + "': " + message;
        }
        return "Shader compilation failed for '"
                + moduleName
                + "': "
                + message
                + "\n"
                + diagnostics;
    }
}
