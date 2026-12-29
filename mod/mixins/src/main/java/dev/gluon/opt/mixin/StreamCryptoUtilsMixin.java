package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.net.GluonCipherRegistry;
import net.minecraft.util.crypto.StreamCryptoUtils;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import java.security.Key;

/**
 * Captures AES-128 key/IV pairs when {@link StreamCryptoUtils#getCipher} creates
 * a stream cipher so {@link CipherBaseMixin} can attach the Rust AES-NI fast path.
 */
@Mixin(StreamCryptoUtils.class)
public abstract class StreamCryptoUtilsMixin {
    @Inject(
            method = "getCipher(ILjava/security/Key;Ljavax/crypto/spec/IvParameterSpec;)Ljavax/crypto/Cipher;",
            at = @At("RETURN")
    )
    private static void gluon$captureKeyIv(
            int mode,
            Key key,
            IvParameterSpec iv,
            CallbackInfoReturnable<Cipher> cir
    ) {
        GluonRuntime runtime = GluonRuntime.get();
        if (!runtime.isNativeActive() || !runtime.config().networkCryptoEnabled) {
            return;
        }
        Cipher cipher = cir.getReturnValue();
        if (cipher != null && key != null && iv != null) {
            GluonCipherRegistry.register(cipher, key.getEncoded(), iv.getIV());
        }
    }
}
