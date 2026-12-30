package dev.gluon.opt;

import dev.gluon.opt.compat.GluonCompatDetector;
import dev.gluon.opt.config.GluonConfig;
import dev.gluon.opt.nativeapi.GluonNative;
import dev.gluon.opt.nativeapi.NativeLibraryLoader;
import dev.gluon.opt.section.GluonBitStorageDedup;
import dev.gluon.opt.section.GluonLightDedup;
import dev.gluon.opt.section.GluonSectionSweeper;
import dev.gluon.opt.stats.GluonStats;

import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Process-wide lifecycle controller for Gluon.
 *
 * Silently falls back to pure Java on any native loading error, missing
 * {@code --enable-native-access}, unsupported OS, or ABI mismatch.
 */
public final class GluonRuntime {
    private static final GluonRuntime INSTANCE = new GluonRuntime();
    private static final boolean CLIENT_SIDE = detectClientSide();

    private static boolean detectClientSide() {
        try {
            Class.forName("net.minecraft.client.Minecraft");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isClientSide() {
        return CLIENT_SIDE;
    }

    private volatile GluonConfig config = new GluonConfig();
    private volatile GluonCompatDetector.CompatReport compatReport = GluonCompatDetector.CompatReport.EMPTY;
    private volatile GluonNative nativeApi;
    private volatile String fallbackReason = "not initialized";
    private final GluonStats stats = new GluonStats();
    private final GluonSectionSweeper sweeper = new GluonSectionSweeper();

    private GluonRuntime() {}

    public static GluonRuntime get() {
        return INSTANCE;
    }

    public synchronized void init(Path gameDir) {
        init(gameDir, id -> false);
    }

    public synchronized void init(Path gameDir, Predicate<String> isModLoaded) {
        if (nativeApi != null) {
            return;
        }
        Path configFile = gameDir != null ? gameDir.resolve("config").resolve("gluon.properties") : null;
        this.config = GluonConfig.load(configFile);
        this.compatReport = GluonCompatDetector.apply(this.config, isModLoaded);
        if (!config.enabled) {
            this.fallbackReason = "disabled by config";
            return;
        }
        try {
            Optional<Path> libPath = NativeLibraryLoader.resolve(gameDir);
            if (libPath.isEmpty()) {
                this.fallbackReason = "native library not found";
                stats.recordNativeInitFallback();
                return;
            }
            GluonNative api = new GluonNative(libPath.get());
            int abi = api.abiVersion();
            if (abi != GluonNative.EXPECTED_ABI_VERSION) {
                this.fallbackReason = "ABI mismatch (got " + abi + ", expected " + GluonNative.EXPECTED_ABI_VERSION + ")";
                stats.recordNativeInitFallback();
                return;
            }
            int rc = api.init(config.cpuThreads, config.ioThreads);
            if (rc != GluonNative.STATUS_OK) {
                this.fallbackReason = "gluon_init failed (" + rc + ")";
                stats.recordNativeInitFallback();
                return;
            }
            this.nativeApi = api;
            this.fallbackReason = "";
        } catch (Throwable t) {
            this.nativeApi = null;
            this.fallbackReason = t.getClass().getSimpleName();
            stats.recordNativeInitFallback();
        }
    }

    public boolean isNativeActive() {
        return nativeApi != null;
    }

    public GluonNative nativeApi() {
        return nativeApi;
    }

    public GluonConfig config() {
        return config;
    }

    public GluonCompatDetector.CompatReport compatReport() {
        return compatReport;
    }

    public GluonStats stats() {
        return stats;
    }

    public GluonSectionSweeper sweeper() {
        return sweeper;
    }

    public void onWorldUnload(long worldId) {
        sweeper.clear();
        GluonBitStorageDedup.clear();
        GluonLightDedup.clear();
        GluonNative api = nativeApi;
        if (api != null) {
            api.clearWorld(worldId);
        }
    }

    public String statsReport() {
        GluonNative api = nativeApi;
        GluonNative.StatsSnapshot snap = api != null ? api.getStats() : GluonNative.StatsSnapshot.EMPTY;
        return stats.formatReport(
                api != null,
                fallbackReason,
                snap,
                sweeper.lastHeapRatio(),
                sweeper.lastPressure().name()
        ) + compatReport.formatSummary();
    }

    public synchronized void shutdown() {
        sweeper.clear();
        GluonBitStorageDedup.clear();
        GluonLightDedup.clear();
        GluonNative api = nativeApi;
        nativeApi = null;
        if (api != null) {
            api.shutdown();
            fallbackReason = "shut down";
        }
    }
}
