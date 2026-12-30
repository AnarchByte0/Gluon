package dev.gluon.opt.section;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;

import java.lang.foreign.MemorySegment;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Weak-reference registry that periodically sweeps idle chunk sections and light layers,
 * compressing them off-heap via a single zero-arena batched FFM call using an adaptive
 * Hot / Warm (LZ4) / Cold (Zstd) policy driven by {@code MemoryMXBean} heap pressure.
 *
 * Already-compressed entries are removed from the active scan queue and tracked via a
 * {@link ReferenceQueue} so unloaded chunks free their off-heap Rust allocations automatically.
 */
public final class GluonSectionSweeper {
    public enum MemoryPressure {
        NORMAL,
        PRESSURE,
        CRITICAL
    }

    public interface CompressibleSection {
        long gluonLastAccessMs();

        boolean gluonIsCompressed();

        /**
         * Returns the expected raw byte length when eligible for off-heap compression
         * (without allocating), or {@code 0} to skip.
         */
        int gluonEstimateRawBytes();

        /**
         * Copies raw bytes directly into off-heap {@code dst} at {@code offset} without
         * intermediate heap allocations. Returns bytes written, or {@code 0} to skip.
         */
        int gluonCopyRawTo(MemorySegment dst, long offset, int maxBytes);

        void gluonMarkCompressed(long handle, long expectedAccessMs);
    }

    private static final class CompressedRef extends WeakReference<CompressibleSection> {
        final long handle;

        CompressedRef(CompressibleSection referent, long handle, ReferenceQueue<CompressibleSection> queue) {
            super(referent, queue);
            this.handle = handle;
        }
    }

    private final ConcurrentLinkedQueue<WeakReference<CompressibleSection>> tracked = new ConcurrentLinkedQueue<>();
    private final ReferenceQueue<CompressibleSection> deadQueue = new ReferenceQueue<>();
    private final ConcurrentHashMap<Long, CompressedRef> liveCompressed = new ConcurrentHashMap<>();
    private volatile double lastHeapRatio = 0.0;
    private volatile MemoryPressure lastPressure = MemoryPressure.NORMAL;

    public double lastHeapRatio() {
        return lastHeapRatio;
    }

    public MemoryPressure lastPressure() {
        return lastPressure;
    }

    public void register(CompressibleSection section) {
        if (section == null) {
            return;
        }
        GluonRuntime runtime = GluonRuntime.get();
        var cfg = runtime.config();
        if (!runtime.isNativeActive() || (!cfg.sectionOffheapEnabled && !cfg.lightOffheapEnabled)) {
            return;
        }
        tracked.add(new WeakReference<>(section));
    }

    public void untrackCompressed(long handle) {
        if (handle != 0L) {
            liveCompressed.remove(handle);
        }
    }

    private void reclaimDeadOffHeap(GluonNative api) {
        Reference<? extends CompressibleSection> ref;
        while ((ref = deadQueue.poll()) != null) {
            if (ref instanceof CompressedRef dead && liveCompressed.remove(dead.handle) != null) {
                api.freeSection(dead.handle);
            }
        }
    }

    /**
     * Reclaims off-heap handles for GC'd sections, sweeps up to {@code effectiveBatch} idle
     * uncompressed entries in a single native batch call, and promotes aged Warm (LZ4)
     * entries to Cold (Zstd).
     */
    public int sweepInactive(long worldId, long idleThresholdMs, int maxBatch) {
        return sweepInactive(worldId, idleThresholdMs, maxBatch, 0L);
    }

    /**
     * Budget-aware sweep: defers or halves batch work when {@code avgTickNanos} indicates
     * the server/client tick is close to its 50 ms frame budget (unless heap is {@code CRITICAL}).
     */
    public int sweepInactive(long worldId, long idleThresholdMs, int maxBatch, long avgTickNanos) {
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        var cfg = runtime.config();
        if (api == null || (!cfg.sectionOffheapEnabled && !cfg.lightOffheapEnabled) || maxBatch <= 0) {
            return 0;
        }

        reclaimDeadOffHeap(api);

        double heapRatio = readHeapRatio();
        MemoryPressure pressure = classifyPressure(heapRatio, cfg.adaptiveMemoryEnabled);
        this.lastHeapRatio = heapRatio;
        this.lastPressure = pressure;

        if (pressure != MemoryPressure.CRITICAL && avgTickNanos > 40_000_000L) {
            return 0; // Defer sweep under heavy tick load to protect 1% low / MSPT.
        }
        boolean skipPromote = pressure != MemoryPressure.CRITICAL && avgTickNanos > 25_000_000L;

        long effectiveIdle = idleThresholdMs;
        int effectiveBatch = skipPromote ? Math.max(64, maxBatch / 2) : maxBatch;
        int tier = GluonNative.TIER_WARM_LZ4;
        long promoteMinAge = cfg.sectionColdMs;
        int promoteBatch = 128;

        switch (pressure) {
            case CRITICAL -> {
                effectiveIdle = Math.min(idleThresholdMs, 2_000L);
                effectiveBatch = Math.min(maxBatch * 4, 1024);
                tier = GluonNative.TIER_COLD_ZSTD;
                promoteMinAge = 5_000L;
                promoteBatch = 512;
            }
            case PRESSURE -> {
                effectiveIdle = Math.max(3_000L, idleThresholdMs / 2L);
                effectiveBatch = Math.min(maxBatch * 2, 1024);
                tier = GluonNative.TIER_WARM_LZ4;
                promoteMinAge = Math.max(10_000L, cfg.sectionColdMs / 2L);
                promoteBatch = 256;
            }
            case NORMAL -> {
                // Keep defaults.
            }
        }

        long now = System.currentTimeMillis();
        List<CompressibleSection> candidates = new ArrayList<>(effectiveBatch);
        int[] estSizes = new int[effectiveBatch];
        long[] stamps = new long[effectiveBatch];
        List<WeakReference<CompressibleSection>> candidateRefs = new ArrayList<>(effectiveBatch);
        List<WeakReference<CompressibleSection>> requeue = new ArrayList<>();

        int totalBytes = 0;
        int scanned = 0;
        int scanLimit = Math.max(effectiveBatch * 8, 1024);
        WeakReference<CompressibleSection> ref;
        while (candidates.size() < effectiveBatch && scanned < scanLimit && (ref = tracked.poll()) != null) {
            scanned++;
            CompressibleSection sec = ref.get();
            if (sec == null) {
                continue; // GC collected unloaded chunk section.
            }
            if (sec.gluonIsCompressed()) {
                continue; // Already off-heap; will be re-registered on decompress.
            }
            long accessStamp = sec.gluonLastAccessMs();
            if ((now - accessStamp) >= effectiveIdle) {
                int est = sec.gluonEstimateRawBytes();
                if (est > 0 && (totalBytes + est) <= 64 * 1024 * 1024) {
                    int idx = candidates.size();
                    stamps[idx] = accessStamp;
                    estSizes[idx] = est;
                    totalBytes += est;
                    candidates.add(sec);
                    candidateRefs.add(ref);
                    continue;
                }
            }
            requeue.add(ref);
        }

        for (WeakReference<CompressibleSection> r : requeue) {
            tracked.add(r);
        }

        int offloaded = 0;
        if (!candidates.isEmpty() && totalBytes > 0) {
            try {
                long[] handles = api.storeSectionsBatchDirect(
                        worldId,
                        tier,
                        candidates.size(),
                        totalBytes,
                        (i, dst, off) -> candidates.get(i).gluonCopyRawTo(dst, off, estSizes[i])
                );
                for (int i = 0; i < handles.length; i++) {
                    long h = handles[i];
                    CompressibleSection sec = candidates.get(i);
                    if (h != 0L) {
                        sec.gluonMarkCompressed(h, stamps[i]);
                        if (sec.gluonIsCompressed()) {
                            liveCompressed.put(h, new CompressedRef(sec, h, deadQueue));
                            offloaded++;
                            continue;
                        }
                    }
                    tracked.add(candidateRefs.get(i));
                }
            } catch (Throwable t) {
                for (WeakReference<CompressibleSection> r : candidateRefs) {
                    tracked.add(r);
                }
                runtime.stats().recordSectionFallback();
            }
        }

        if (!skipPromote) {
            api.promoteColdSectionsAsync(worldId, promoteMinAge, promoteBatch);
        }
        return offloaded;
    }

    public static MemoryPressure classifyPressure(double heapRatio, boolean adaptiveEnabled) {
        if (!adaptiveEnabled) {
            return MemoryPressure.NORMAL;
        }
        if (heapRatio >= 0.80) {
            return MemoryPressure.CRITICAL;
        }
        if (heapRatio >= 0.65) {
            return MemoryPressure.PRESSURE;
        }
        return MemoryPressure.NORMAL;
    }

    private static double readHeapRatio() {
        try {
            MemoryUsage usage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            long denom = usage.getMax() > 0 ? usage.getMax() : usage.getCommitted();
            if (denom <= 0) {
                return 0.0;
            }
            return (double) usage.getUsed() / (double) denom;
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    public void clear() {
        tracked.clear();
        liveCompressed.clear();
        while (deadQueue.poll() != null) {
            // Drain stale references.
        }
    }
}
