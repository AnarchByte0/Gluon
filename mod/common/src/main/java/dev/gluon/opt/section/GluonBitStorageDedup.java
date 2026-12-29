package dev.gluon.opt.section;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, weak-reference canonical table for Copy-on-Write sharing of identical
 * {@code SimpleBitStorage} {@code long[]} arrays (primarily between the integrated
 * singleplayer server and client, and across identical biome/block sections).
 *
 * Uses exact {@link Arrays#equals(long[], long[])} verification on every hit.
 */
public final class GluonBitStorageDedup {
    private static final int MAX_KEYS = 8192;
    private static final int MAX_BUCKET_SIZE = 4;

    private record ArrayKey(int hash, int len) {}

    private static final ConcurrentHashMap<ArrayKey, List<WeakReference<long[]>>> TABLE =
            new ConcurrentHashMap<>();
    private static final AtomicLong DEDUP_HITS = new AtomicLong();

    private GluonBitStorageDedup() {}

    /**
     * Returns a canonical live {@code long[]} with identical contents to {@code raw},
     * or registers and returns {@code raw} itself if not already present.
     */
    public static long[] intern(long[] raw) {
        if (raw == null || raw.length == 0) {
            return raw;
        }
        ArrayKey key = new ArrayKey(Arrays.hashCode(raw), raw.length);
        List<WeakReference<long[]>> bucket = TABLE.get(key);
        if (bucket != null) {
            synchronized (bucket) {
                Iterator<WeakReference<long[]>> it = bucket.iterator();
                while (it.hasNext()) {
                    long[] existing = it.next().get();
                    if (existing == null) {
                        it.remove();
                        continue;
                    }
                    if (existing == raw || Arrays.equals(existing, raw)) {
                        if (existing != raw) {
                            DEDUP_HITS.incrementAndGet();
                        }
                        return existing;
                    }
                }
                if (bucket.size() < MAX_BUCKET_SIZE) {
                    bucket.add(new WeakReference<>(raw));
                }
                return raw;
            }
        }

        if (TABLE.size() >= MAX_KEYS) {
            TABLE.clear();
        }
        List<WeakReference<long[]>> created = new ArrayList<>(2);
        created.add(new WeakReference<>(raw));
        List<WeakReference<long[]>> raced = TABLE.putIfAbsent(key, created);
        if (raced == null) {
            return raw;
        }
        synchronized (raced) {
            Iterator<WeakReference<long[]>> it = raced.iterator();
            while (it.hasNext()) {
                long[] existing = it.next().get();
                if (existing == null) {
                    it.remove();
                    continue;
                }
                if (existing == raw || Arrays.equals(existing, raw)) {
                    if (existing != raw) {
                        DEDUP_HITS.incrementAndGet();
                    }
                    return existing;
                }
            }
            if (raced.size() < MAX_BUCKET_SIZE) {
                raced.add(new WeakReference<>(raw));
            }
            return raw;
        }
    }

    public static long dedupHits() {
        return DEDUP_HITS.get();
    }

    public static void clear() {
        TABLE.clear();
        DEDUP_HITS.set(0L);
    }
}
