package dev.gluon.opt.mixin.density;

import dev.gluon.opt.density.GluonDensityOps;

import dev.gluon.opt.nativeapi.GluonNative;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Rust SIMD fast path for {@link UnaryFunction.LeakyReLUSampler} when the factor is
 * exactly {@code 0.5} (halfNegative) or {@code 0.25} (quarterNegative); other factors
 * keep the vanilla loop.
 */
@Mixin(UnaryFunction.LeakyReLUSampler.class)
public abstract class LeakyReluSamplerMixin {
    @Shadow
    private DensitySampler input;

    @Shadow
    private float negativeFactor;

    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void gluon$sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume, CallbackInfo ci) {
        int op;
        if (negativeFactor == 0.5f) {
            op = GluonNative.DENSITY_HALF_NEGATIVE;
        } else if (negativeFactor == 0.25f) {
            op = GluonNative.DENSITY_QUARTER_NEGATIVE;
        } else {
            return;
        }
        if (GluonDensityOps.sampleUnary(input, op, buffer, context, volume, 0.0f, 0.0f)) {
            ci.cancel();
        }
    }
}
