package dev.gluon.opt.section;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Lock-free, zero-allocation direct-mapped cache for global NBT {@code StringTag}
 * canonicalization across chunks, entities, block entities, items, and packets.
 *
 * Pure Java (no Minecraft types on compile classpath). Fixed 8,192 slots (~64 KB),
 * zero {@code WeakReference}, zero {@code HashMap$Node}.
 */
public final class GluonNbtStringDedup {
    private static final int SLOTS = 8192;
    private static final int MASK = SLOTS - 1;

    private static final AtomicReferenceArray<String> KEYS = new AtomicReferenceArray<>(SLOTS);
    private static final AtomicReferenceArray<Object> VALUES = new AtomicReferenceArray<>(SLOTS);
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong COLLISIONS = new AtomicLong();

    private GluonNbtStringDedup() {}

    @SuppressWarnings("unchecked")
    public static <T> T get(String s) {
        int slot = s.hashCode() & MASK;
        String k = KEYS.get(slot);
        if (k != null && s.equals(k)) {
            Object v = VALUES.get(slot);
            if (v != null) {
                HITS.incrementAndGet();
                return (T) v;
            }
        } else if (k != null) {
            COLLISIONS.incrementAndGet();
        }
        return null;
    }

    public static void put(String s, Object tag) {
        int slot = s.hashCode() & MASK;
        String existing = KEYS.get(slot);
        if (existing != null && !existing.equals(s)) {
            COLLISIONS.incrementAndGet();
        }
        VALUES.lazySet(slot, tag);
        KEYS.lazySet(slot, s);
    }

    public static long hits() {
        return HITS.get();
    }

    public static long collisions() {
        return COLLISIONS.get();
    }

    public static void clear() {
        for (int i = 0; i < SLOTS; i++) {
            KEYS.lazySet(i, null);
            VALUES.lazySet(i, null);
        }
        HITS.set(0L);
        COLLISIONS.set(0L);
    }
}
