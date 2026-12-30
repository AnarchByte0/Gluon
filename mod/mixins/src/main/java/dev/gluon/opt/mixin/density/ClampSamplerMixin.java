package dev.gluon.opt.mixin.density;

import dev.gluon.opt.density.GluonDensityOps;

import dev.gluon.opt.nativeapi.GluonNative;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Rust SIMD fast path for {@link ClampFunction.Sampler#sampleVolume}. */
@Mixin(ClampFunction.Sampler.class)
public abstract class ClampSamplerMixin {
    @Shadow
    private DensitySampler input;

    @Shadow
    private float min;

    @Shadow
    private float max;

    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void gluon$sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume, CallbackInfo ci) {
        if (GluonDensityOps.sampleUnary(input, GluonNative.DENSITY_CLAMP, buffer, context, volume, min, max)) {
            ci.cancel();
        }
    }
}
