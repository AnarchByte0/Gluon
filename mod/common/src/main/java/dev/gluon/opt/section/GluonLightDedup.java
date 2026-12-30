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
 * vanilla {@code DataLayer} {@code byte[2048]} light nibble arrays.
 *
 * Uses exact {@link Arrays#equals(byte[], byte[])} verification on every hit.
 */
public final class GluonLightDedup {
    private static final int MAX_KEYS = 8192;
    private static final int MAX_BUCKET_SIZE = 4;

    private record ArrayKey(int hash, int len) {}

    private static final ConcurrentHashMap<ArrayKey, List<WeakReference<byte[]>>> TABLE =
            new ConcurrentHashMap<>();
    private static final AtomicLong DEDUP_HITS = new AtomicLong();
    private static final AtomicLong HOMOGENOUS_COMPACTED = new AtomicLong();

    private GluonLightDedup() {}

    /**
     * Returns a canonical live {@code byte[]} with identical contents to {@code raw},
     * or registers and returns {@code raw} itself if not already present.
     */
    public static byte[] intern(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return raw;
        }
        ArrayKey key = new ArrayKey(Arrays.hashCode(raw), raw.length);
        List<WeakReference<byte[]>> bucket = TABLE.get(key);
        if (bucket != null) {
            synchronized (bucket) {
                Iterator<WeakReference<byte[]>> it = bucket.iterator();
                while (it.hasNext()) {
                    byte[] existing = it.next().get();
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
        List<WeakReference<byte[]>> created = new ArrayList<>(2);
        created.add(new WeakReference<>(raw));
        List<WeakReference<byte[]>> raced = TABLE.putIfAbsent(key, created);
        if (raced == null) {
            return raw;
        }
        synchronized (raced) {
            Iterator<WeakReference<byte[]>> it = raced.iterator();
            while (it.hasNext()) {
                byte[] existing = it.next().get();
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

    public static void recordHomogenousCompacted() {
        HOMOGENOUS_COMPACTED.incrementAndGet();
    }

    public static long dedupHits() {
        return DEDUP_HITS.get();
    }

    public static long homogenousCompacted() {
        return HOMOGENOUS_COMPACTED.get();
    }

    public static void clear() {
        TABLE.clear();
        DEDUP_HITS.set(0L);
        HOMOGENOUS_COMPACTED.set(0L);
    }
}
