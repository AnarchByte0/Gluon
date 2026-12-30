package dev.gluon.opt.section;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, weak-reference canonicalization tables for client-side baked model data
 * ({@code BakedQuad} vertex positions and {@code BakedQuad$MaterialInfo} records).
 *
 * Pure Java (no Minecraft/JOML types on compile classpath).
 */
public final class GluonClientDedup {
    private static final int MAX_VEC3 = 16384;
    private static final int MAX_MATERIALS = 8192;

    private record Vec3Key(int xBits, int yBits, int zBits) {}

    private static final ConcurrentHashMap<Vec3Key, WeakReference<Object>> VEC3_TABLE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, WeakReference<Object>> MATERIAL_TABLE =
            new ConcurrentHashMap<>();
    private static final AtomicLong VEC3_HITS = new AtomicLong();
    private static final AtomicLong MATERIAL_HITS = new AtomicLong();

    private GluonClientDedup() {}

    @SuppressWarnings("unchecked")
    public static <T> T internVec3(int xBits, int yBits, int zBits, T vec) {
        if (vec == null) {
            return null;
        }
        Vec3Key key = new Vec3Key(xBits, yBits, zBits);
        WeakReference<Object> ref = VEC3_TABLE.get(key);
        if (ref != null) {
            Object existing = ref.get();
            if (existing != null) {
                if (existing != vec) {
                    VEC3_HITS.incrementAndGet();
                }
                return (T) existing;
            }
            VEC3_TABLE.remove(key, ref);
        }
        if (VEC3_TABLE.size() >= MAX_VEC3) {
            VEC3_TABLE.clear();
        }
        WeakReference<Object> racedRef = VEC3_TABLE.putIfAbsent(key, new WeakReference<>(vec));
        if (racedRef != null) {
            Object existing = racedRef.get();
            if (existing != null) {
                if (existing != vec) {
                    VEC3_HITS.incrementAndGet();
                }
                return (T) existing;
            }
        }
        return vec;
    }

    @SuppressWarnings("unchecked")
    public static <T> T internMaterialInfo(T info) {
        if (info == null) {
            return null;
        }
        WeakReference<Object> ref = MATERIAL_TABLE.get(info);
        if (ref != null) {
            Object existing = ref.get();
            if (existing != null) {
                if (existing != info) {
                    MATERIAL_HITS.incrementAndGet();
                }
                return (T) existing;
            }
            MATERIAL_TABLE.remove(info, ref);
        }
        if (MATERIAL_TABLE.size() >= MAX_MATERIALS) {
            MATERIAL_TABLE.clear();
        }
        WeakReference<Object> racedRef = MATERIAL_TABLE.putIfAbsent(info, new WeakReference<>(info));
        if (racedRef != null) {
            Object existing = racedRef.get();
            if (existing != null) {
                if (existing != info) {
                    MATERIAL_HITS.incrementAndGet();
                }
                return (T) existing;
            }
        }
        return info;
    }

    public static long vec3Hits() {
        return VEC3_HITS.get();
    }

    public static long materialHits() {
        return MATERIAL_HITS.get();
    }

    public static long totalHits() {
        return VEC3_HITS.get() + MATERIAL_HITS.get();
    }

    public static void clear() {
        VEC3_TABLE.clear();
        MATERIAL_TABLE.clear();
        VEC3_HITS.set(0L);
        MATERIAL_HITS.set(0L);
    }
}
