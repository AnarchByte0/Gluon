package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;
import dev.gluon.opt.net.GluonCipherRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.CipherBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.crypto.Cipher;

/**
 * Accelerates Netty {@code AES-128-CFB8} encryption/decryption using Rust's
 * x86_64 AES-NI fast path and 16-block parallel decryptor, with zero-copy
 * direct {@link ByteBuf} support via Java 25 FFM {@code MemorySegment.ofBuffer}.
 */
@Mixin(CipherBase.class)
public abstract class CipherBaseMixin {
    @Unique
    private long gluonCipherHandle = 0L;

    @Inject(method = "<init>(Ljavax/crypto/Cipher;)V", at = @At("RETURN"))
    private void gluon$attachNativeCipher(Cipher jceCipher, CallbackInfo ci) {
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().networkCryptoEnabled) {
            return;
        }
        GluonCipherRegistry.KeyIv kv = GluonCipherRegistry.take(jceCipher);
        if (kv == null) {
            return;
        }
        long handle = api.createCipherWithIv(kv.key(), kv.iv());
        if (handle != 0L) {
            this.gluonCipherHandle = handle;
            GluonCipherRegistry.trackCleanup(this, api, handle);
        }
    }

    @Inject(
            method = "encipher(Lio/netty/buffer/ByteBuf;Lio/netty/buffer/ByteBuf;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void gluon$encipherAesNi(ByteBuf in, ByteBuf out, CallbackInfo ci) {
        long handle = this.gluonCipherHandle;
        if (handle == 0L) {
            return;
        }
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().networkCryptoEnabled) {
            return;
        }
        int mark = in.readerIndex();
        int outMark = out.writerIndex();
        try {
            int readable = in.readableBytes();
            if (readable == 0) {
                ci.cancel();
                return;
            }
            if (out.isDirect() && out.nioBufferCount() == 1) {
                out.ensureWritable(readable);
                int wIdx = out.writerIndex();
                in.readBytes(out, wIdx, readable);
                out.writerIndex(wIdx + readable);
                if (api.encryptDirectInPlace(handle, out.nioBuffer(wIdx, readable))) {
                    ci.cancel();
                    return;
                }
                out.writerIndex(outMark);
                in.readerIndex(mark);
            }
            byte[] data = new byte[readable];
            in.readBytes(data);
            byte[] encrypted = api.encrypt(handle, data);
            out.writeBytes(encrypted);
            ci.cancel();
        } catch (Throwable t) {
            out.writerIndex(outMark);
            in.readerIndex(mark);
            this.gluonCipherHandle = 0L;
            runtime.stats().recordNetFallback();
        }
    }

    @Inject(
            method = "decipher(Lio/netty/channel/ChannelHandlerContext;Lio/netty/buffer/ByteBuf;)Lio/netty/buffer/ByteBuf;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void gluon$decipherAesNi(
            ChannelHandlerContext ctx,
            ByteBuf in,
            CallbackInfoReturnable<ByteBuf> cir
    ) {
        long handle = this.gluonCipherHandle;
        if (handle == 0L) {
            return;
        }
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().networkCryptoEnabled) {
            return;
        }
        int mark = in.readerIndex();
        ByteBuf directOut = null;
        try {
            int readable = in.readableBytes();
            directOut = ctx.alloc().directBuffer(readable);
            in.readBytes(directOut, readable);
            if (directOut.isDirect() && directOut.nioBufferCount() == 1
                    && api.decryptDirectInPlace(handle, directOut.nioBuffer(0, readable))) {
                cir.setReturnValue(directOut);
                directOut = null;
                return;
            }
            directOut.release();
            directOut = null;
            in.readerIndex(mark);

            byte[] data = new byte[readable];
            in.readBytes(data);
            byte[] decrypted = api.decrypt(handle, data);
            ByteBuf outBuf = ctx.alloc().heapBuffer(decrypted.length);
            outBuf.writeBytes(decrypted);
            cir.setReturnValue(outBuf);
        } catch (Throwable t) {
            if (directOut != null) {
                directOut.release();
            }
            in.readerIndex(mark);
            this.gluonCipherHandle = 0L;
            runtime.stats().recordNetFallback();
        }
    }
}
