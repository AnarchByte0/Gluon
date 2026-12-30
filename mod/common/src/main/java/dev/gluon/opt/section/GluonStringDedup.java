package dev.gluon.opt.section;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded canonicalization tables for {@code Identifier} namespace and path strings.
 *
 * Pure Java (no Minecraft types on compile classpath). Shares duplicate strings across
 * registries, models, recipes, advancements, and NBT lookups on both client and server.
 */
public final class GluonStringDedup {
    private static final int MAX_NAMESPACES = 1024;
    private static final int MAX_PATHS = 32768;

    private static final ConcurrentHashMap<String, String> NAMESPACES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, WeakReference<String>> PATHS = new ConcurrentHashMap<>();
    private static final AtomicLong HITS = new AtomicLong();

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
        WeakReference<String> ref = PATHS.get(s);
        if (ref != null) {
            String existing = ref.get();
            if (existing != null) {
                if (existing != s) {
                    HITS.incrementAndGet();
                }
                return existing;
            }
            PATHS.remove(s, ref);
        }
        if (PATHS.size() >= MAX_PATHS) {
            PATHS.clear();
        }
        WeakReference<String> created = new WeakReference<>(s);
        WeakReference<String> racedRef = PATHS.putIfAbsent(s, created);
        if (racedRef != null) {
            String existing = racedRef.get();
            if (existing != null) {
                if (existing != s) {
                    HITS.incrementAndGet();
                }
                return existing;
            }
        }
        return s;
    }

    public static long hits() {
        return HITS.get();
    }

    public static void clear() {
        NAMESPACES.clear();
        PATHS.clear();
        HITS.set(0L);
    }
}
