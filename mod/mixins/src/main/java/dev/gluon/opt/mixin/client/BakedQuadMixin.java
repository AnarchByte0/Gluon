package dev.gluon.opt.mixin.client;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.section.GluonClientDedup;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Client-only deduplication of {@link BakedQuad} vertex position vectors ({@link Vector3fc}).
 */
@Mixin(BakedQuad.class)
public abstract class BakedQuadMixin {
    @Shadow
    @Final
    @Mutable
    private Vector3fc position0;

    @Shadow
    @Final
    @Mutable
    private Vector3fc position1;

    @Shadow
    @Final
    @Mutable
    private Vector3fc position2;

    @Shadow
    @Final
    @Mutable
    private Vector3fc position3;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void gluon$dedupPositions(CallbackInfo ci) {
        if (!GluonRuntime.get().config().dedupClientModels) {
            return;
        }
        if (this.position0 != null) {
            this.position0 = GluonClientDedup.internVec3(
                    Float.floatToIntBits(this.position0.x()),
                    Float.floatToIntBits(this.position0.y()),
                    Float.floatToIntBits(this.position0.z()),
                    this.position0
            );
        }
        if (this.position1 != null) {
            this.position1 = GluonClientDedup.internVec3(
                    Float.floatToIntBits(this.position1.x()),
                    Float.floatToIntBits(this.position1.y()),
                    Float.floatToIntBits(this.position1.z()),
                    this.position1
            );
        }
        if (this.position2 != null) {
            this.position2 = GluonClientDedup.internVec3(
                    Float.floatToIntBits(this.position2.x()),
                    Float.floatToIntBits(this.position2.y()),
                    Float.floatToIntBits(this.position2.z()),
                    this.position2
            );
        }
        if (this.position3 != null) {
            this.position3 = GluonClientDedup.internVec3(
                    Float.floatToIntBits(this.position3.x()),
                    Float.floatToIntBits(this.position3.y()),
                    Float.floatToIntBits(this.position3.z()),
                    this.position3
            );
        }
    }
}
