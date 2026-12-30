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
 * 2. {@code <gameDir>/.gluon/natives/<libName>} (legacy {@code <gameDir>/gluon/natives/} also honored)
 * 3. Bundled JAR resource {@code /META-INF/natives/<platformId>/<libName>},
 *    extracted to {@code <gameDir>/.gluon/natives-cache/<platformId>/}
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
        } else if (arch.equals("riscv64")) {
            archPart = "riscv64";
        } else {
            return Optional.empty();
        }

        return Optional.of(osPart + "-" + archPart);
    }

    /**
     * Bundled-native candidates in preference order. On musl-based Linux
     * (Alpine etc.) the musl build is tried before the glibc build, matching
     * the per-platform artifacts shipped by CI ({@code linux-<arch>-musl}).
     */
    public static java.util.List<String> platformCandidates(String platformId) {
        if (platformId.startsWith("linux-")) {
            String archPart = platformId.substring("linux-".length());
            if ((archPart.equals("x86_64") || archPart.equals("aarch64")) && isMuslLinux(archPart)) {
                return java.util.List.of(platformId + "-musl", platformId);
            }
        }
        return java.util.List.of(platformId);
    }

    private static boolean isMuslLinux(String archPart) {
        try {
            return Files.exists(Path.of("/etc/alpine-release"))
                    || Files.exists(Path.of("/lib/libc.musl-" + archPart + ".so.1"))
                    || Files.exists(Path.of("/lib/libc.musl.so.1"));
        } catch (Throwable t) {
            return false;
        }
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
            Path local = gameDir.resolve(".gluon").resolve("natives").resolve(libName);
            if (Files.isRegularFile(local)) {
                return Optional.of(local);
            }
            // Legacy pre-.gluon location, kept for existing manual installs.
            Path legacy = gameDir.resolve("gluon").resolve("natives").resolve(libName);
            if (Files.isRegularFile(legacy)) {
                return Optional.of(legacy);
            }
        }

        for (String candidate : platformCandidates(platformId)) {
            String resourcePath = "/META-INF/natives/" + candidate + "/" + libName;
            try (InputStream in = NativeLibraryLoader.class.getResourceAsStream(resourcePath)) {
                if (in == null) {
                    continue;
                }
                Path cacheDir = (gameDir != null ? gameDir.resolve(".gluon") : Path.of(System.getProperty("java.io.tmpdir"), ".gluon"))
                        .resolve("natives-cache")
                        .resolve(candidate);
                Files.createDirectories(cacheDir);
                Path target = cacheDir.resolve(libName);
                Path tmp = cacheDir.resolve(libName + ".tmp");
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                return Optional.of(target);
            } catch (IOException ignored) {
                // Try the next candidate.
            }
        }
        return Optional.empty();
    }
}
