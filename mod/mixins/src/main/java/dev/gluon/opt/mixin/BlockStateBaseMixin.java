package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.section.GluonStateCacheDedup;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;

/**
 * Deduplicates immutable {@code BlockBehaviour$BlockStateBase$Cache} instances and
 * {@code occlusionShapesByFace} arrays (including backing {@code SubShape},
 * {@code SliceShape}, and {@code boolean[]} allocations) during block state initialization.
 *
 * Uses cached reflection for the package-private {@code Cache} class and exact AABB
 * value equality so block collision/occlusion semantics remain 100% identical.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseMixin {
    @Unique
    private static final boolean GLUON_CACHE_REFLECT_OK;
    @Unique
    private static final Field GLUON_CACHE_FIELD;
    @Unique
    private static final Field GLUON_CACHE_COLLISION_FIELD;
    @Unique
    private static final Field GLUON_CACHE_LARGE_FIELD;
    @Unique
    private static final Field GLUON_CACHE_FULL_FIELD;
    @Unique
    private static final Field GLUON_CACHE_STURDY_FIELD;
    @Unique
    private static final Field GLUON_EMPTY_OCCLUSION_FIELD;
    @Unique
    private static final Field GLUON_FULL_OCCLUSION_FIELD;

    static {
        boolean ok = false;
        Field cacheF = null;
        Field collisionF = null;
        Field largeF = null;
        Field fullF = null;
        Field sturdyF = null;
        Field emptyOccF = null;
        Field fullOccF = null;
        try {
            cacheF = BlockBehaviour.BlockStateBase.class.getDeclaredField("cache");
            cacheF.setAccessible(true);
            Class<?> cacheClass = Class.forName("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase$Cache");
            collisionF = cacheClass.getDeclaredField("collisionShape");
            collisionF.setAccessible(true);
            largeF = cacheClass.getDeclaredField("largeCollisionShape");
            largeF.setAccessible(true);
            fullF = cacheClass.getDeclaredField("isCollisionShapeFullBlock");
            fullF.setAccessible(true);
            sturdyF = cacheClass.getDeclaredField("faceSturdy");
            sturdyF.setAccessible(true);
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        try {
            emptyOccF = BlockBehaviour.BlockStateBase.class.getDeclaredField("EMPTY_OCCLUSION_SHAPES");
            emptyOccF.setAccessible(true);
            fullOccF = BlockBehaviour.BlockStateBase.class.getDeclaredField("FULL_BLOCK_OCCLUSION_SHAPES");
            fullOccF.setAccessible(true);
        } catch (Throwable ignored) {
            emptyOccF = null;
            fullOccF = null;
        }
        GLUON_CACHE_REFLECT_OK = ok;
        GLUON_CACHE_FIELD = cacheF;
        GLUON_CACHE_COLLISION_FIELD = collisionF;
        GLUON_CACHE_LARGE_FIELD = largeF;
        GLUON_CACHE_FULL_FIELD = fullF;
        GLUON_CACHE_STURDY_FIELD = sturdyF;
        GLUON_EMPTY_OCCLUSION_FIELD = emptyOccF;
        GLUON_FULL_OCCLUSION_FIELD = fullOccF;
    }

    @Shadow
    private VoxelShape[] occlusionShapesByFace;

    @Inject(method = "initCache()V", at = @At("RETURN"))
    private void gluon$dedupStateCache(CallbackInfo ci) {
        if (!GluonRuntime.get().config().dedupBlockStateCache) {
            return;
        }
        try {
            VoxelShape[] faces = this.occlusionShapesByFace;
            if (faces != null && faces.length == 6 && !gluonIsSharedFacesArray(faces)) {
                GluonFacesKey facesKey = gluonBuildFacesKey(faces);
                if (facesKey != null) {
                    VoxelShape[] canonicalFaces = GluonStateCacheDedup.internFaces(facesKey, faces);
                    if (canonicalFaces != faces) {
                        this.occlusionShapesByFace = canonicalFaces;
                    }
                }
            }

            if (GLUON_CACHE_REFLECT_OK) {
                Object cacheObj = GLUON_CACHE_FIELD.get(this);
                if (cacheObj != null) {
                    VoxelShape collision = (VoxelShape) GLUON_CACHE_COLLISION_FIELD.get(cacheObj);
                    boolean large = GLUON_CACHE_LARGE_FIELD.getBoolean(cacheObj);
                    boolean full = GLUON_CACHE_FULL_FIELD.getBoolean(cacheObj);
                    boolean[] sturdy = (boolean[]) GLUON_CACHE_STURDY_FIELD.get(cacheObj);
                    GluonShapeKey shapeKey = gluonBuildShapeKey(collision);
                    if (shapeKey != null && sturdy != null) {
                        int sturdyLen = sturdy.length;
                        int sturdyMask = 0;
                        for (int i = 0; i < sturdyLen && i < 31; i++) {
                            if (sturdy[i]) {
                                sturdyMask |= (1 << i);
                            }
                        }
                        if (sturdyLen <= 31) {
                            GluonCacheKey cacheKey = new GluonCacheKey(shapeKey, sturdyLen, sturdyMask, large, full);
                            Object canonicalCache = GluonStateCacheDedup.internCache(cacheKey, cacheObj);
                            if (canonicalCache != cacheObj) {
                                GLUON_CACHE_FIELD.set(this, canonicalCache);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Non-fatal: keep original state cache instance.
        }
    }

    @Unique
    private static boolean gluonIsSharedFacesArray(VoxelShape[] faces) {
        try {
            if (GLUON_EMPTY_OCCLUSION_FIELD != null && faces == GLUON_EMPTY_OCCLUSION_FIELD.get(null)) {
                return true;
            }
            if (GLUON_FULL_OCCLUSION_FIELD != null && faces == GLUON_FULL_OCCLUSION_FIELD.get(null)) {
                return true;
            }
        } catch (Throwable ignored) {
            // Fall through to key check.
        }
        return false;
    }

    @Unique
    private static GluonShapeKey gluonBuildShapeKey(VoxelShape shape) {
        if (shape == null) {
            return null;
        }
        if (shape.isEmpty()) {
            return GluonShapeKey.EMPTY;
        }
        if (shape == Shapes.block()) {
            return GluonShapeKey.FULL_BLOCK;
        }
        List<AABB> aabbs = shape.toAabbs();
        int count = aabbs.size();
        if (count == 0) {
            return GluonShapeKey.EMPTY;
        }
        if (count > 16) {
            return null; // Skip overly complex shapes to bound key cost.
        }
        double[] coords = new double[count * 6];
        for (int i = 0; i < count; i++) {
            AABB b = aabbs.get(i);
            int base = i * 6;
            coords[base] = b.minX;
            coords[base + 1] = b.minY;
            coords[base + 2] = b.minZ;
            coords[base + 3] = b.maxX;
            coords[base + 4] = b.maxY;
            coords[base + 5] = b.maxZ;
        }
        return new GluonShapeKey((byte) 2, coords, Arrays.hashCode(coords));
    }

    @Unique
    private static GluonFacesKey gluonBuildFacesKey(VoxelShape[] faces) {
        GluonShapeKey[] keys = new GluonShapeKey[6];
        int hash = 1;
        for (int i = 0; i < 6; i++) {
            GluonShapeKey k = gluonBuildShapeKey(faces[i]);
            if (k == null) {
                return null;
            }
            keys[i] = k;
            hash = 31 * hash + k.hashCode();
        }
        return new GluonFacesKey(keys, hash);
    }

    @Unique
    private static final class GluonShapeKey {
        static final GluonShapeKey EMPTY = new GluonShapeKey((byte) 0, null, 0);
        static final GluonShapeKey FULL_BLOCK = new GluonShapeKey((byte) 1, null, 1);

        final byte kind;
        final double[] coords;
        final int hash;

        GluonShapeKey(byte kind, double[] coords, int hash) {
            this.kind = kind;
            this.coords = coords;
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof GluonShapeKey other)) {
                return false;
            }
            return kind == other.kind && Arrays.equals(coords, other.coords);
        }
    }

    @Unique
    private static final class GluonFacesKey {
        final GluonShapeKey[] faces;
        final int hash;

        GluonFacesKey(GluonShapeKey[] faces, int hash) {
            this.faces = faces;
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof GluonFacesKey other)) {
                return false;
            }
            return Arrays.equals(faces, other.faces);
        }
    }

    @Unique
    private record GluonCacheKey(
            GluonShapeKey collisionShape,
            int sturdyLen,
            int sturdyMask,
            boolean largeCollisionShape,
            boolean isCollisionShapeFullBlock
    ) {}
}
