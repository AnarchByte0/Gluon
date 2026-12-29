package dev.gluon.opt.nativeapi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Optional;

/**
 * Resolves the platform-appropriate {@code gluon_ffi} native library from:
 * 1. {@code -Dgluon.native.path=<path>}
 * 2. {@code <gameDir>/gluon/natives/<libName>}
 * 3. Bundled JAR resource {@code /META-INF/natives/<platformId>/<libName>}
 */
public final class NativeLibraryLoader {
    private NativeLibraryLoader() {}

    public static Optional<String> detectPlatformId() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);

        String osPart;
        if (os.contains("win")) {
            osPart = "windows";
        } else if (os.contains("linux")) {
            osPart = "linux";
        } else if (os.contains("mac") || os.contains("darwin")) {
            osPart = "macos";
        } else {
            return Optional.empty();
        }

        String archPart;
        if (arch.equals("amd64") || arch.equals("x86_64")) {
            archPart = "x86_64";
        } else if (arch.equals("aarch64") || arch.equals("arm64")) {
            archPart = "aarch64";
        } else {
            return Optional.empty();
        }

        return Optional.of(osPart + "-" + archPart);
    }

    public static String libraryFileName(String platformId) {
        if (platformId.startsWith("windows-")) {
            return "gluon_ffi.dll";
        }
        if (platformId.startsWith("macos-")) {
            return "libgluon_ffi.dylib";
        }
        return "libgluon_ffi.so";
    }

    public static Optional<Path> resolve(Path gameDir) {
        String prop = System.getProperty("gluon.native.path");
        if (prop != null && !prop.isBlank()) {
            Path explicit = Path.of(prop.trim()).toAbsolutePath();
            if (Files.isRegularFile(explicit)) {
                return Optional.of(explicit);
            }
        }

        Optional<String> platformOpt = detectPlatformId();
        if (platformOpt.isEmpty()) {
            return Optional.empty();
        }
        String platformId = platformOpt.get();
        String libName = libraryFileName(platformId);

        if (gameDir != null) {
            Path local = gameDir.resolve("gluon").resolve("natives").resolve(libName);
            if (Files.isRegularFile(local)) {
                return Optional.of(local);
            }
        }

        String resourcePath = "/META-INF/natives/" + platformId + "/" + libName;
        try (InputStream in = NativeLibraryLoader.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return Optional.empty();
            }
            Path cacheDir = (gameDir != null ? gameDir.resolve("gluon") : Path.of(System.getProperty("java.io.tmpdir"), "gluon"))
                    .resolve("natives-cache")
                    .resolve(platformId);
            Files.createDirectories(cacheDir);
            Path target = cacheDir.resolve(libName);
            Path tmp = cacheDir.resolve(libName + ".tmp");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            return Optional.of(target);
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }
}
