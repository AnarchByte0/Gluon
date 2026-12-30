package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.section.GluonNbtStringDedup;
import net.minecraft.nbt.StringTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Globally deduplicates immutable {@link StringTag} instances via a lock-free
 * direct-mapped cache, cutting NBT heap churn across chunks, entities, block
 * entities, items, and structures on both client and server.
 */
@Mixin(StringTag.class)
public abstract class StringTagMixin {
    @Inject(method = "valueOf(Ljava/lang/String;)Lnet/minecraft/nbt/StringTag;", at = @At("HEAD"), cancellable = true)
    private static void gluon$tryCachedStringTag(String value, CallbackInfoReturnable<StringTag> cir) {
        if (value == null || value.isEmpty() || value.length() > 128
                || !GluonRuntime.get().config().dedupNbtStrings) {
            return;
        }
        StringTag cached = GluonNbtStringDedup.get(value);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "valueOf(Ljava/lang/String;)Lnet/minecraft/nbt/StringTag;", at = @At("RETURN"))
    private static void gluon$storeStringTag(String value, CallbackInfoReturnable<StringTag> cir) {
        if (value == null || value.isEmpty() || value.length() > 128
                || !GluonRuntime.get().config().dedupNbtStrings) {
            return;
        }
        StringTag created = cir.getReturnValue();
        if (created != null) {
            GluonNbtStringDedup.put(value, created);
        }
    }
}
