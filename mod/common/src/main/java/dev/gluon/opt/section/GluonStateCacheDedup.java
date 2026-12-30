package dev.gluon.opt.section;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded canonicalization table for immutable {@code BlockBehaviour$BlockStateBase$Cache}
 * objects and {@code occlusionShapesByFace} arrays.
 *
 * Pure Java (no Minecraft types on compile classpath); exact value keys are built by
 * {@code BlockStateBaseMixin} from {@code VoxelShape} bounds/AABBs.
 */
public final class GluonStateCacheDedup {
    private static final int MAX_ENTRIES = 4096;

    private static final ConcurrentHashMap<Object, Object> CACHE_TABLE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, Object> FACES_TABLE = new ConcurrentHashMap<>();
    private static final AtomicLong CACHE_HITS = new AtomicLong();
    private static final AtomicLong FACES_HITS = new AtomicLong();

    private GluonStateCacheDedup() {}

    public static Object internCache(Object key, Object value) {
        if (key == null || value == null) {
            return value;
        }
        Object existing = CACHE_TABLE.get(key);
        if (existing != null) {
            if (existing != value) {
                CACHE_HITS.incrementAndGet();
            }
            return existing;
        }
        if (CACHE_TABLE.size() >= MAX_ENTRIES) {
            return value;
        }
        Object raced = CACHE_TABLE.putIfAbsent(key, value);
        if (raced != null) {
            if (raced != value) {
                CACHE_HITS.incrementAndGet();
            }
            return raced;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    public static <T> T internFaces(Object key, T value) {
        if (key == null || value == null) {
            return value;
        }
        Object existing = FACES_TABLE.get(key);
        if (existing != null) {
            if (existing != value) {
                FACES_HITS.incrementAndGet();
            }
            return (T) existing;
        }
        if (FACES_TABLE.size() >= MAX_ENTRIES) {
            return value;
        }
        Object raced = FACES_TABLE.putIfAbsent(key, value);
        if (raced != null) {
            if (raced != value) {
                FACES_HITS.incrementAndGet();
            }
            return (T) raced;
        }
        return value;
    }

    public static long cacheHits() {
        return CACHE_HITS.get();
    }

    public static long facesHits() {
        return FACES_HITS.get();
    }

    public static long totalHits() {
        return CACHE_HITS.get() + FACES_HITS.get();
    }

    public static void clear() {
        CACHE_TABLE.clear();
        FACES_TABLE.clear();
        CACHE_HITS.set(0L);
        FACES_HITS.set(0L);
    }
}
