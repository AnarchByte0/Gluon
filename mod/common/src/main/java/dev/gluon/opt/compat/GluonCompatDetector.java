package dev.gluon.opt.compat;

import dev.gluon.opt.config.GluonConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * Detects known performance/optimization mods and automatically disables
 * overlapping Gluon modules when {@link GluonConfig#autoCompatEnabled} is true.
 */
public final class GluonCompatDetector {
    private static final String[] C2ME_IDS = {"c2me", "c2me-opts-chunkio", "c2me-base"};
    private static final String[] NET_CONFLICT_IDS = {"krypton", "velocity-native"};
    private static final String[] LIGHT_CONFLICT_IDS = {"scalablelux", "starlight", "phosphor"};
    private static final String[] COMPAT_INFO_IDS = {
            "sodium",
            "lithium",
            "ferritecore",
            "modernfix",
            "immediatelyfast",
            "iris",
            "distanthorizons",
            "voxy"
    };

    private GluonCompatDetector() {}

    public record CompatReport(List<String> detectedMods, List<String> autoDisabled) {
        public static final CompatReport EMPTY = new CompatReport(List.of(), List.of());

        public CompatReport {
            detectedMods = List.copyOf(detectedMods);
            autoDisabled = List.copyOf(autoDisabled);
        }

        public String formatSummary() {
            if (detectedMods.isEmpty() && autoDisabled.isEmpty()) {
                return "";
            }
            return " | compat=detected:[" + String.join(",", detectedMods)
                    + "] auto-off:[" + String.join(",", autoDisabled) + "]";
        }
    }

    public static CompatReport apply(GluonConfig cfg, Predicate<String> isModLoaded) {
        if (cfg == null || isModLoaded == null) {
            return CompatReport.EMPTY;
        }
        List<String> detected = new ArrayList<>();
        List<String> disabled = new ArrayList<>();

        String c2meMatch = findFirstLoaded(isModLoaded, C2ME_IDS);
        if (c2meMatch != null) {
            detected.add(c2meMatch);
            if (cfg.autoCompatEnabled && (cfg.anvilIoEnabled || cfg.anvilWriteZlibEnabled)) {
                cfg.anvilIoEnabled = false;
                cfg.anvilWriteZlibEnabled = false;
                disabled.add("anvil_io(c2me)");
            }
        }

        String netMatch = findFirstLoaded(isModLoaded, NET_CONFLICT_IDS);
        if (netMatch != null) {
            detected.add(netMatch);
            if (cfg.autoCompatEnabled && (cfg.networkCodecEnabled || cfg.networkCryptoEnabled)) {
                cfg.networkCodecEnabled = false;
                cfg.networkCryptoEnabled = false;
                disabled.add("network(krypton)");
            }
        }

        String lightMatch = findFirstLoaded(isModLoaded, LIGHT_CONFLICT_IDS);
        if (lightMatch != null) {
            detected.add(lightMatch);
            if (cfg.autoCompatEnabled && cfg.lightOffheapEnabled) {
                cfg.lightOffheapEnabled = false;
                disabled.add("light_offheap(" + lightMatch + ")");
            }
        }

        for (String id : COMPAT_INFO_IDS) {
            if (safeIsLoaded(isModLoaded, id)) {
                detected.add(id);
                if (id.equals("ferritecore") && cfg.autoCompatEnabled
                        && (cfg.stripThreadingDetector || cfg.dedupBlockStateCache || cfg.dedupClientModels)) {
                    cfg.stripThreadingDetector = false;
                    cfg.dedupBlockStateCache = false;
                    cfg.dedupClientModels = false;
                    disabled.add("state_dedup(ferritecore)");
                }
            }
        }

        return new CompatReport(
                Collections.unmodifiableList(detected),
                Collections.unmodifiableList(disabled)
        );
    }

    private static String findFirstLoaded(Predicate<String> isModLoaded, String[] ids) {
        for (String id : ids) {
            if (safeIsLoaded(isModLoaded, id)) {
                return id;
            }
        }
        return null;
    }

    private static boolean safeIsLoaded(Predicate<String> isModLoaded, String id) {
        try {
            return isModLoaded.test(id);
        } catch (Throwable ignored) {
            return false;
        }
    }
}
