package dev.gluon.opt.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Zero-dependency properties configuration with per-module kill-switches.
 */
public final class GluonConfig {
    public boolean enabled = true;
    public boolean anvilIoEnabled = true;
    public boolean anvilWriteZlibEnabled = true;
    public boolean sectionOffheapEnabled = true;
    public boolean lightOffheapEnabled = true;
    public boolean cowDedupEnabled = true;
    public boolean stripThreadingDetector = true;
    public boolean dedupBlockStateCache = true;
    public boolean dedupIdentifiers = true;
    public boolean dedupNbtStrings = true;
    public boolean dedupClientModels = true;
    public boolean singleplayerZeroCopyEnabled = true;
    public boolean autoCompatEnabled = true;
    public boolean adaptiveMemoryEnabled = true;
    public boolean networkCodecEnabled = true;
    public boolean networkCryptoEnabled = true;
    public boolean densitySimdEnabled = true;
    public boolean glfsEnabled = true;
    public int cpuThreads = 0; // 0 = auto (cores / 4, clamped 2..4)
    public int ioThreads = 1;  // dedicated small I/O pool
    public int sectionIdleMs = 4_000;
    public int sectionColdMs = 12_000;
    public int sectionSweepIntervalTicks = 30;
    public int sectionSweepBatch = 1024;
    public int sectionMinLongs = 4;

    public static GluonConfig load(Path configFile) {
        GluonConfig cfg = new GluonConfig();
        if (configFile == null) {
            return cfg;
        }
        if (Files.exists(configFile)) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(configFile)) {
                props.load(in);
                cfg.enabled = getBool(props, "enabled", cfg.enabled);
                cfg.anvilIoEnabled = getBool(props, "anvil_io_enabled", cfg.anvilIoEnabled);
                cfg.anvilWriteZlibEnabled = getBool(props, "anvil_write_zlib_enabled", cfg.anvilWriteZlibEnabled);
                cfg.sectionOffheapEnabled = getBool(props, "section_offheap_enabled", cfg.sectionOffheapEnabled);
                cfg.lightOffheapEnabled = getBool(props, "light_offheap_enabled", cfg.lightOffheapEnabled);
                cfg.cowDedupEnabled = getBool(props, "cow_dedup_enabled", cfg.cowDedupEnabled);
                cfg.stripThreadingDetector = getBool(props, "strip_threading_detector", cfg.stripThreadingDetector);
                cfg.dedupBlockStateCache = getBool(props, "dedup_blockstate_cache", cfg.dedupBlockStateCache);
                cfg.dedupIdentifiers = getBool(props, "dedup_identifiers", cfg.dedupIdentifiers);
                cfg.dedupNbtStrings = getBool(props, "dedup_nbt_strings", cfg.dedupNbtStrings);
                cfg.dedupClientModels = getBool(props, "dedup_client_models", cfg.dedupClientModels);
                cfg.singleplayerZeroCopyEnabled = getBool(props, "singleplayer_zero_copy_enabled", cfg.singleplayerZeroCopyEnabled);
                cfg.autoCompatEnabled = getBool(props, "auto_compat_enabled", cfg.autoCompatEnabled);
                cfg.adaptiveMemoryEnabled = getBool(props, "adaptive_memory_enabled", cfg.adaptiveMemoryEnabled);
                cfg.networkCodecEnabled = getBool(props, "network_codec_enabled", cfg.networkCodecEnabled);
                cfg.networkCryptoEnabled = getBool(props, "network_crypto_enabled", cfg.networkCryptoEnabled);
                cfg.densitySimdEnabled = getBool(props, "density_simd_enabled", cfg.densitySimdEnabled);
                cfg.glfsEnabled = getBool(props, "glfs_enabled", cfg.glfsEnabled);
                cfg.cpuThreads = getInt(props, "cpu_threads", cfg.cpuThreads, 0, 64);
                cfg.ioThreads = getInt(props, "io_threads", cfg.ioThreads, 1, 8);
                cfg.sectionIdleMs = getInt(props, "section_idle_ms", cfg.sectionIdleMs, 1000, 600_000);
                cfg.sectionColdMs = getInt(props, "section_cold_ms", cfg.sectionColdMs, 5_000, 3_600_000);
                cfg.sectionSweepIntervalTicks = getInt(props, "section_sweep_interval_ticks", cfg.sectionSweepIntervalTicks, 20, 2400);
                cfg.sectionSweepBatch = getInt(props, "section_sweep_batch", cfg.sectionSweepBatch, 16, 2048);
                cfg.sectionMinLongs = getInt(props, "section_min_longs", cfg.sectionMinLongs, 4, 1024);
            } catch (IOException ignored) {
                // Keep defaults on unreadable config.
            }
        } else {
            cfg.save(configFile);
        }
        return cfg;
    }

    public void save(Path configFile) {
        if (configFile == null) {
            return;
        }
        try {
            Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Properties props = new Properties();
            props.setProperty("enabled", Boolean.toString(enabled));
            props.setProperty("anvil_io_enabled", Boolean.toString(anvilIoEnabled));
            props.setProperty("anvil_write_zlib_enabled", Boolean.toString(anvilWriteZlibEnabled));
            props.setProperty("section_offheap_enabled", Boolean.toString(sectionOffheapEnabled));
            props.setProperty("light_offheap_enabled", Boolean.toString(lightOffheapEnabled));
            props.setProperty("cow_dedup_enabled", Boolean.toString(cowDedupEnabled));
            props.setProperty("strip_threading_detector", Boolean.toString(stripThreadingDetector));
            props.setProperty("dedup_blockstate_cache", Boolean.toString(dedupBlockStateCache));
            props.setProperty("dedup_identifiers", Boolean.toString(dedupIdentifiers));
            props.setProperty("dedup_nbt_strings", Boolean.toString(dedupNbtStrings));
            props.setProperty("dedup_client_models", Boolean.toString(dedupClientModels));
            props.setProperty("singleplayer_zero_copy_enabled", Boolean.toString(singleplayerZeroCopyEnabled));
            props.setProperty("auto_compat_enabled", Boolean.toString(autoCompatEnabled));
            props.setProperty("adaptive_memory_enabled", Boolean.toString(adaptiveMemoryEnabled));
            props.setProperty("network_codec_enabled", Boolean.toString(networkCodecEnabled));
            props.setProperty("network_crypto_enabled", Boolean.toString(networkCryptoEnabled));
            props.setProperty("density_simd_enabled", Boolean.toString(densitySimdEnabled));
            props.setProperty("glfs_enabled", Boolean.toString(glfsEnabled));
            props.setProperty("cpu_threads", Integer.toString(cpuThreads));
            props.setProperty("io_threads", Integer.toString(ioThreads));
            props.setProperty("section_idle_ms", Integer.toString(sectionIdleMs));
            props.setProperty("section_cold_ms", Integer.toString(sectionColdMs));
            props.setProperty("section_sweep_interval_ticks", Integer.toString(sectionSweepIntervalTicks));
            props.setProperty("section_sweep_batch", Integer.toString(sectionSweepBatch));
            props.setProperty("section_min_longs", Integer.toString(sectionMinLongs));
            try (OutputStream out = Files.newOutputStream(configFile)) {
                props.store(out, "Gluon optimization configuration (kill-switch per module)");
            }
        } catch (IOException ignored) {
            // Non-fatal: continue with in-memory values.
        }
    }

    private static boolean getBool(Properties p, String key, boolean def) {
        String raw = p.getProperty(key);
        if (raw == null) {
            return def;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static int getInt(Properties p, String key, int def, int min, int max) {
        String raw = p.getProperty(key);
        if (raw == null) {
            return def;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, val));
        } catch (NumberFormatException ignored) {
            return def;
        }
    }
}
