package dev.gluon.opt.mixin.client;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.section.GluonClientDedup;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Client-only canonicalization of immutable {@link BakedQuad.MaterialInfo} records.
 */
@Mixin(BakedQuad.MaterialInfo.class)
public abstract class BakedQuadMaterialInfoMixin {
    @Inject(method = "of", at = @At("RETURN"), cancellable = true)
    private static void gluon$dedupMaterialInfo(CallbackInfoReturnable<BakedQuad.MaterialInfo> cir) {
        if (!GluonRuntime.get().config().dedupClientModels) {
            return;
        }
        BakedQuad.MaterialInfo val = cir.getReturnValue();
        BakedQuad.MaterialInfo canonical = GluonClientDedup.internMaterialInfo(val);
        if (canonical != val) {
            cir.setReturnValue(canonical);
        }
    }
}
