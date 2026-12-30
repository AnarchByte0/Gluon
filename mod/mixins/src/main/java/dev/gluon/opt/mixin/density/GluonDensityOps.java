package dev.gluon.opt.mixin.density;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/**
 * Shared fast-path for density sampler {@code sampleVolume} implementations:
 * sample the input sampler(s) exactly like vanilla, then apply the pure
 * element-wise operation in Rust instead of the per-element {@code get/set} loop.
 * <p>
 * Gate: native active, {@code density_simd_enabled}, and a minimum batch size so
 * FFM call overhead never hurts small volumes. On any native failure the input is
 * re-sampled to restore raw values and the caller falls through to vanilla code.
 */
public final class GluonDensityOps {
    private static final int MIN_BATCH = 1024;

    private GluonDensityOps() {
    }

    public static boolean sampleUnary(
            DensitySampler input, int op, DensityBuffer buffer,
            SamplerContext context, DensityVolume volume, float p0, float p1) {
        GluonNative api = gate(buffer);
        if (api == null) {
            return false;
        }
        if (op == GluonNative.DENSITY_CLAMP && !(p0 <= p1)) {
            return false; // also rejects NaN bounds like vanilla Math.clamp preconditions
        }
        input.sampleVolume(context, buffer, volume);
        boolean applied = api.densityBatchOpRange(
                op, buffer.asArrayUnsafe(), 0, buffer.size(), null, 0, p0, p1);
        if (!applied) {
            input.sampleVolume(context, buffer, volume); // restore raw values for vanilla rerun
            return false;
        }
        GluonRuntime.get().stats().recordDensityBatch();
        return true;
    }

    public static boolean sampleBinary(
            DensitySampler left, DensitySampler right, int op, DensityBuffer buffer,
            SamplerContext context, DensityVolume volume) {
        GluonNative api = gate(buffer);
        if (api == null) {
            return false;
        }
        left.sampleVolume(context, buffer, volume);
        ScopedDensityBuffer scoped = context.acquireBuffer(volume);
        boolean applied = false;
        try {
            right.sampleVolume(context, scoped, volume);
            int n = buffer.size();
            applied = api.densityBatchOpRange(
                    op, buffer.asArrayUnsafe(), 0, n, scoped.asArrayUnsafe(), 0, 0.0f, 0.0f);
            if (!applied) {
                left.sampleVolume(context, buffer, volume); // restore raw values for vanilla rerun
            }
        } finally {
            scoped.close();
        }
        if (applied) {
            GluonRuntime.get().stats().recordDensityBatch();
        }
        return applied;
    }

    private static GluonNative gate(DensityBuffer buffer) {
        if (buffer == null || buffer.size() < MIN_BATCH) {
            return null;
        }
        GluonRuntime runtime = GluonRuntime.get();
        if (!runtime.config().densitySimdEnabled || !runtime.isNativeActive()) {
            return null;
        }
        return runtime.nativeApi();
    }
}
