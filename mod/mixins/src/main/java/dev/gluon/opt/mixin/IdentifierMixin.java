package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.section.GluonStringDedup;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Deduplicates {@link Identifier} namespace and path strings across registries,
 * models, recipes, advancements, and NBT lookups on both client and server.
 */
@Mixin(Identifier.class)
public abstract class IdentifierMixin {
    @Shadow
    @Final
    @Mutable
    private String namespace;

    @Shadow
    @Final
    @Mutable
    private String path;

    @Inject(method = "<init>(Ljava/lang/String;Ljava/lang/String;)V", at = @At("RETURN"))
    private void gluon$dedupIdentifier(String ns, String p, CallbackInfo ci) {
        if (!GluonRuntime.get().config().dedupIdentifiers) {
            return;
        }
        this.namespace = GluonStringDedup.internNamespace(this.namespace);
        this.path = GluonStringDedup.internPath(this.path);
    }
}
