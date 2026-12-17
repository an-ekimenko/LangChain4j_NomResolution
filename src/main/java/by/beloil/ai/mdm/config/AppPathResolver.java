package by.beloil.ai.mdm.config;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Utility class for resolving file paths relative to the application's execution root.
 *
 * <pre>
 * Resolution rules:
 *   - Packaged JAR: resolves relative to the directory containing the executable {@code .jar}
 *   - Local IDE:    falls back to the current working directory ({@code user.dir})
 * </pre>
 */
public final class AppPathResolver {

    /**
     * Prevents instantiation of this utility class.
     */
    private AppPathResolver() {}

    /**
     * Resolves a path relative to the application's execution root directory.
     *
     * @param relativePath the relative path to resolve (e.g., {@code "config/properties.yaml"})
     * @return the resolved {@link Path}, or the unadjusted relative path if location lookup fails
     */
    public static Path resolve(String relativePath) {
        try {
            Path codeSource = Path.of(AppPathResolver.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path baseDir = Files.isRegularFile(codeSource)
                    ? codeSource.getParent()
                    : Path.of("").toAbsolutePath();
            return baseDir.resolve(relativePath);
        } catch (Exception e) {
            return Path.of(relativePath);
        }
    }
}
