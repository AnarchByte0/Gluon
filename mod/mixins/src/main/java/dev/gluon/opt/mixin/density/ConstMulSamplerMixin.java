package dev.gluon.opt.mixin.density;

import dev.gluon.opt.density.GluonDensityOps;

import dev.gluon.opt.nativeapi.GluonNative;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Rust SIMD fast path for {@link BinaryFunction.ConstMulSampler#sampleVolume}. */
@Mixin(BinaryFunction.ConstMulSampler.class)
public abstract class ConstMulSamplerMixin {
    @Shadow
    private DensitySampler left;

    @Shadow
    private float right;

    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void gluon$sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume, CallbackInfo ci) {
        if (GluonDensityOps.sampleUnary(left, GluonNative.DENSITY_MUL, buffer, context, volume, right, 0.0f)) {
            ci.cancel();
        }
    }
}
