package dev.gluon.opt.stats;

import dev.gluon.opt.nativeapi.GluonNative;
import dev.gluon.opt.section.GluonBitStorageDedup;
import dev.gluon.opt.section.GluonClientDedup;
import dev.gluon.opt.section.GluonLightDedup;
import dev.gluon.opt.section.GluonNbtStringDedup;
import dev.gluon.opt.section.GluonStateCacheDedup;
import dev.gluon.opt.section.GluonStringDedup;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks Java-side fallback counts and formats the {@code /gluonstats} report.
 */
public final class GluonStats {
    private final AtomicLong nativeInitFallbacks = new AtomicLong();
    private final AtomicLong anvilFallbacks = new AtomicLong();
    private final AtomicLong sectionFallbacks = new AtomicLong();
    private final AtomicLong netFallbacks = new AtomicLong();
    private final AtomicLong localZeroCopyChunks = new AtomicLong();
    private final AtomicLong densityBatches = new AtomicLong();
    private final AtomicLong glfsOk = new AtomicLong();
    private final AtomicLong glfsFallbacks = new AtomicLong();
    private final AtomicLong glfsExtractFail = new AtomicLong();
    private final AtomicLong glfsDecodeFail = new AtomicLong();
    private final AtomicLong glfsBuildFail = new AtomicLong();
    private final AtomicLong glfsStashFail = new AtomicLong();
    private final AtomicLong glfsRawEmpty = new AtomicLong();
    public static volatile String lastGlfsError = null;

    public void recordNativeInitFallback() {
        nativeInitFallbacks.incrementAndGet();
    }

    public void recordAnvilFallback() {
        anvilFallbacks.incrementAndGet();
    }

    public void recordSectionFallback() {
        sectionFallbacks.incrementAndGet();
    }

    public void recordNetFallback() {
        netFallbacks.incrementAndGet();
    }

    public void recordLocalZeroCopy() {
        localZeroCopyChunks.incrementAndGet();
    }

    public void recordDensityBatch() {
        densityBatches.incrementAndGet();
    }

    public long densityBatches() {
        return densityBatches.get();
    }

    public void recordGlfsOk() {
        glfsOk.incrementAndGet();
    }

    public void recordGlfsFallback() {
        glfsFallbacks.incrementAndGet();
    }

    public void recordGlfsRawEmpty() {
        glfsRawEmpty.incrementAndGet();
        glfsFallbacks.incrementAndGet();
    }

    public void recordGlfsExtractFail() {
        glfsExtractFail.incrementAndGet();
        glfsFallbacks.incrementAndGet();
    }

    public void recordGlfsDecodeFail() {
        glfsDecodeFail.incrementAndGet();
        glfsFallbacks.incrementAndGet();
    }

    public void recordGlfsBuildFail() {
        glfsBuildFail.incrementAndGet();
        glfsFallbacks.incrementAndGet();
    }

    public void recordGlfsStashFail() {
        glfsStashFail.incrementAndGet();
        glfsFallbacks.incrementAndGet();
    }

    public long localZeroCopyChunks() {
        return localZeroCopyChunks.get();
    }

    public long totalFallbacks() {
        return nativeInitFallbacks.get()
                + anvilFallbacks.get()
                + sectionFallbacks.get()
                + netFallbacks.get();
    }

    public String formatReport(
            boolean nativeActive,
            String fallbackReason,
            GluonNative.StatsSnapshot snap,
            double heapRatio,
            String pressureLabel
    ) {
        String mode = nativeActive ? "NATIVE (Rust FFM)" : "JAVA FALLBACK (" + fallbackReason + ")";
        long cowHits = GluonBitStorageDedup.dedupHits() + GluonLightDedup.dedupHits();
        long lightCompacted = GluonLightDedup.homogenousCompacted();
        long stateDedup = GluonStateCacheDedup.totalHits();
        long idDedup = GluonStringDedup.hits();
        long nbtStr = GluonNbtStringDedup.hits();
        long modelDedup = GluonClientDedup.totalHits();
        long localZc = localZeroCopyChunks.get();
        String cowSuffix = cowHits > 0 ? " cow=" + cowHits : "";
        String lightSuffix = lightCompacted > 0 ? " lightCompact=" + lightCompacted : "";
        String stateSuffix = stateDedup > 0 ? " stateDedup=" + stateDedup : "";
        String idSuffix = idDedup > 0 ? " idDedup=" + idDedup : "";
        String nbtSuffix = nbtStr > 0 ? " nbtStr=" + nbtStr : "";
        String modelSuffix = modelDedup > 0 ? " modelDedup=" + modelDedup : "";
        String zcSuffix = localZc > 0 ? " localZC=" + localZc : "";
        String densitySuffix = densityBatches.get() > 0 ? " density=" + densityBatches.get() : "";
        String glfsSuffix = glfsOk.get() > 0 ? " glfs=" + glfsOk.get() : "";
        String glfsFbSuffix = glfsFallbacks.get() > 0 ? " glfsFb=" + glfsFallbacks.get() : "";
        String glfsWhySuffix = "";
        if (glfsFallbacks.get() > 0) {
            glfsWhySuffix = " glfsWhy=R" + glfsRawEmpty.get()
                    + "/E" + glfsExtractFail.get()
                    + "/D" + glfsDecodeFail.get()
                    + "/B" + glfsBuildFail.get()
                    + "/S" + glfsStashFail.get();
            String err = lastGlfsError;
            if (err != null && !err.isEmpty()) {
                glfsWhySuffix = glfsWhySuffix + " glfsErr=" + err;
            }
        }
        String nbtColSuffix = GluonNbtStringDedup.collisions() > 0 ? " nbtCol=" + GluonNbtStringDedup.collisions() : "";
        String idColSuffix = GluonStringDedup.collisions() > 0 ? " idCol=" + GluonStringDedup.collisions() : "";
        return String.format(
                Locale.ROOT,
                "[Gluon] mode=%s | off-heap=%.2f MB (%d sections, cold=%d, ratio=%.2fx)%s%s%s%s%s%s%s%s%s%s%s%s%s | heap=%.0f%%(%s) | io=%d ops (avg=%.2f ms) | threads=cpu:%d io:%d | ciphers=%d | fallbacks=%d (init:%d anvil:%d sec:%d net:%d)",
                mode,
                snap.offHeapMb(),
                snap.storedSections(),
                snap.coldSections(),
                snap.compressionRatio(),
                cowSuffix,
                lightSuffix,
                stateSuffix,
                idSuffix,
                nbtSuffix,
                modelSuffix,
                zcSuffix,
                densitySuffix,
                glfsSuffix,
                glfsFbSuffix,
                glfsWhySuffix,
                nbtColSuffix,
                idColSuffix,
                heapRatio * 100.0,
                pressureLabel,
                snap.ioReadOps(),
                snap.avgIoMs(),
                snap.cpuThreads(),
                snap.ioThreads(),
                snap.activeCiphers(),
                totalFallbacks(),
                nativeInitFallbacks.get(),
                anvilFallbacks.get(),
                sectionFallbacks.get(),
                netFallbacks.get()
        );
    }
}
