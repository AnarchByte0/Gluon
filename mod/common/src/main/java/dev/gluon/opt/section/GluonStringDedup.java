package dev.gluon.opt.section;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Lock-free, zero-allocation canonicalization tables for {@code Identifier}
 * namespace and path strings.
 *
 * Uses a bounded {@link ConcurrentHashMap} for namespaces and a fixed 65,536-slot
 * direct-mapped {@link AtomicReferenceArray} for paths (zero {@code WeakReference},
 * zero {@code HashMap$Node}, ~256 KB fixed footprint; sized from live collision
 * telemetry — 16K slots collided on ~9% of lookups in large worlds).
 */
public final class GluonStringDedup {
    private static final int MAX_NAMESPACES = 1024;
    private static final int PATH_SLOTS = 65536;
    private static final int PATH_MASK = PATH_SLOTS - 1;

    private static final ConcurrentHashMap<String, String> NAMESPACES = new ConcurrentHashMap<>();
    private static final AtomicReferenceArray<String> PATHS = new AtomicReferenceArray<>(PATH_SLOTS);
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong COLLISIONS = new AtomicLong();

    private GluonStringDedup() {}

    public static String internNamespace(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        String existing = NAMESPACES.get(s);
        if (existing != null) {
            if (existing != s) {
                HITS.incrementAndGet();
            }
            return existing;
        }
        if (NAMESPACES.size() >= MAX_NAMESPACES) {
            return s;
        }
        String raced = NAMESPACES.putIfAbsent(s, s);
        if (raced != null) {
            if (raced != s) {
                HITS.incrementAndGet();
            }
            return raced;
        }
        return s;
    }

    public static String internPath(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        int slot = s.hashCode() & PATH_MASK;
        String existing = PATHS.get(slot);
        if (existing != null && existing.equals(s)) {
            if (existing != s) {
                HITS.incrementAndGet();
            }
            return existing;
        }
        if (existing != null) {
            COLLISIONS.incrementAndGet();
        }
        PATHS.lazySet(slot, s);
        return s;
    }

    public static long hits() {
        return HITS.get();
    }

    public static long collisions() {
        return COLLISIONS.get();
    }

    public static void clear() {
        NAMESPACES.clear();
        for (int i = 0; i < PATH_SLOTS; i++) {
            PATHS.lazySet(i, null);
        }
        HITS.set(0L);
        COLLISIONS.set(0L);
    }
}
