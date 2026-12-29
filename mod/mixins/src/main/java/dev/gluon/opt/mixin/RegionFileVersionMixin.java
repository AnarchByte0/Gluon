package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.io.GluonZlibOutputStream;
import dev.gluon.opt.nativeapi.GluonNative;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.OutputStream;

/**
 * Accelerates Anvil {@code .mca} chunk writes (auto-save / {@code save-all}) using
 * Rust {@code zlib-rs} while keeping the on-disk format 100% standard vanilla zlib.
 */
@Mixin(RegionFileVersion.class)
public abstract class RegionFileVersionMixin {
    @Shadow
    @Final
    private int id;

    @Inject(
            method = "wrap(Ljava/io/OutputStream;)Ljava/io/OutputStream;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void gluon$wrapZlibRsOutput(OutputStream out, CallbackInfoReturnable<OutputStream> cir) {
        if (this.id != 2) {
            return; // Only accelerate standard DEFLATE/zlib (id == 2).
        }
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        var cfg = runtime.config();
        if (api == null || !cfg.anvilIoEnabled || !cfg.anvilWriteZlibEnabled) {
            return;
        }
        cir.setReturnValue(new GluonZlibOutputStream(out, api));
    }
}
